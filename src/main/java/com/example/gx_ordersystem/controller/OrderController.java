package com.example.gx_ordersystem.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.example.gx_ordersystem.common.Result;
import com.example.gx_ordersystem.entity.Customer;
import com.example.gx_ordersystem.entity.DebtRecord;
import com.example.gx_ordersystem.entity.DebtRepayment;
import com.example.gx_ordersystem.entity.RepaymentRecord;
import com.example.gx_ordersystem.entity.SaleOrder;
import com.example.gx_ordersystem.entity.SaleOrderItem;
import com.example.gx_ordersystem.entity.UserCustomer;
import com.example.gx_ordersystem.service.CustomerService;
import com.example.gx_ordersystem.service.DebtRecordService;
import com.example.gx_ordersystem.service.DebtRepaymentService;
import com.example.gx_ordersystem.service.RepaymentRecordService;
import com.example.gx_ordersystem.service.SaleOrderItemService;
import com.example.gx_ordersystem.service.SaleOrderService;
import com.example.gx_ordersystem.service.UserCustomerService;
import com.example.gx_ordersystem.util.ExcelUtil;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 订单管理控制器
 * 处理销售订单相关的HTTP请求，提供订单、订单明细、欠款记录的增删改查RESTful API
 *
 * 数据隔离：每个用户只能看到自己创建的订单（通过 sale_order.user_id 实现）
 * 欠款隔离：每个用户与客户之间的欠款金额独立存储在 user_customer.debt_amount 中
 */
@RestController
@RequestMapping("/api/order")
public class OrderController {

    @Autowired
    private SaleOrderService saleOrderService;
    @Autowired
    private SaleOrderItemService saleOrderItemService;
    @Autowired
    private DebtRecordService debtRecordService;
    @Autowired
    private CustomerService customerService;
    @Autowired
    private UserCustomerService userCustomerService;
    @Autowired
    private RepaymentRecordService repaymentRecordService;
    @Autowired
    private DebtRepaymentService debtRepaymentService;

    /** 退单抵扣在还款记录里的备注前缀（用于作废/修改退单时回退抵扣） */
    private static final String REFUND_OFFSET_PREFIX = "退单抵扣:";

    /**
     * 从请求中获取当前登录用户ID
     */
    private Long getCurrentUserId(HttpServletRequest request) {
        return (Long) request.getAttribute("userId");
    }

    /**
     * 检查当前用户是否关联了指定客户
     */
    private boolean isCustomerLinked(Long customerId, HttpServletRequest request) {
        Long userId = getCurrentUserId(request);
        return userCustomerService.lambdaQuery()
                .eq(UserCustomer::getUserId, userId)
                .eq(UserCustomer::getCustomerId, customerId)
                .count() > 0;
    }

    /**
     * 检查订单是否属于当前用户
     */
    private boolean isOrderOwner(SaleOrder order, HttpServletRequest request) {
        if (order == null || order.getUserId() == null) {
            return false;
        }
        return order.getUserId().equals(getCurrentUserId(request));
    }

    /**
     * 获取当前用户对指定客户的实时欠款金额（直接从 debt_record 计算，不依赖 user_customer 缓存）
     */
    private BigDecimal getUserCustomerDebt(Long userId, Long customerId) {
        List<DebtRecord> debts = debtRecordService.lambdaQuery()
                .eq(DebtRecord::getUserId, userId)
                .eq(DebtRecord::getCustomerId, customerId)
                .in(DebtRecord::getStatus, Arrays.asList("UNSETTLED", "PARTIAL"))
                .list();
        return debts.stream()
                .map(d -> d.getAmount().subtract(
                        d.getSettledAmount() != null ? d.getSettledAmount() : BigDecimal.ZERO))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }


    /**
     * 获取客户当前未结清欠款（直接从 debt_record 按未结净额计算）
     */
    private BigDecimal getCustomerUnsettledDebt(Long userId, Long customerId) {
        return getUserCustomerDebt(userId, customerId);
    }

    /**
     * 退单（应收金额为负）校验
     * 规则：不填本次收款；退单金额不能超过客户当前欠款；没有欠款的客户不能开退单
     *
     * @param orderNo 修改退单时传旧单号，本单已抵扣的部分可重新用于抵扣
     * @return 校验不通过时返回提示语，通过返回 null
     */
    private String checkRefundAmount(Long userId, Long customerId, String orderNo,
                                     BigDecimal receivableAmount, BigDecimal receivedAmount) {
        if (receivableAmount == null || receivableAmount.compareTo(BigDecimal.ZERO) >= 0) {
            return null;
        }
        BigDecimal refundAmount = receivableAmount.negate(); // 退单金额（正数）
        if (receivedAmount != null && receivedAmount.compareTo(BigDecimal.ZERO) != 0) {
            return "退单不需要填写本次收款";
        }
        // 当前欠款 + 本单已抵扣的金额 = 本单可用的抵扣额度
        BigDecimal available = getCustomerUnsettledDebt(userId, customerId)
                .add(refundOffsetAmount(userId, orderNo));
        if (available.compareTo(BigDecimal.ZERO) <= 0) {
            return "该客户当前没有欠款，不能开退单";
        }
        if (refundAmount.compareTo(available) > 0) {
            return "退单金额 " + refundAmount.toPlainString() + " 元不能大于客户当前欠款 "
                    + available.toPlainString() + " 元";
        }
        return null;
    }

    /**
     * 查询某张退单已经抵扣出去的金额（没有则为 0）
     */
    private BigDecimal refundOffsetAmount(Long userId, String orderNo) {
        if (orderNo == null || orderNo.isBlank()) {
            return BigDecimal.ZERO;
        }
        RepaymentRecord record = repaymentRecordService.lambdaQuery()
                .eq(RepaymentRecord::getUserId, userId)
                .eq(RepaymentRecord::getRemark, REFUND_OFFSET_PREFIX + orderNo)
                .one();
        return record != null && record.getAmount() != null ? record.getAmount() : BigDecimal.ZERO;
    }

    /**
     * 退单抵扣：把退单金额对应到该客户「进行中」的订单上做还款核销（不是只冲减客户总欠款）
     *
     * 抵扣顺序:
     * 1) 按退单里每个商品的编号，从时间最早的进行中订单开始，抵扣该订单里同一商品编号的金额；
     * 2) 所有进行中订单的该商品都抵完后还有剩余，则按时间最早的订单剩余欠款金额继续抵扣；
     * 3) 直到退单金额抵扣完成。
     * 每笔抵扣同时更新对应订单的已收款/本次欠款/状态，核销明细写入 debt_repayment，作废/修改退单时可原样回退
     */
    private void applyRefundOffset(SaleOrder order, BigDecimal refundAmount) {
        if (refundAmount == null || refundAmount.compareTo(BigDecimal.ZERO) <= 0) {
            return;
        }
        // 同一张单只保留一份抵扣记录
        cancelRefundOffset(order.getUserId(), order.getOrderNo());

        // 1. 退单里的商品及金额（按商品编号汇总，退单金额为负，取绝对值）
        Map<String, BigDecimal> refundByProduct = new java.util.LinkedHashMap<>();
        for (SaleOrderItem item : saleOrderItemService.lambdaQuery()
                .eq(SaleOrderItem::getOrderId, order.getId()).list()) {
            String code = item.getProductCode() != null ? item.getProductCode().trim() : "";
            BigDecimal amount = item.getAmount() != null ? item.getAmount() : BigDecimal.ZERO;
            if (amount.compareTo(BigDecimal.ZERO) < 0) {
                amount = amount.negate();
            }
            if (amount.compareTo(BigDecimal.ZERO) > 0) {
                refundByProduct.merge(code, amount, BigDecimal::add);
            }
        }

        // 2. 客户仍在进行中的订单欠款（按欠款产生时间从早到晚）
        List<DebtRecord> activeDebts = new ArrayList<>();
        Map<Long, SaleOrder> orderMap = new HashMap<>();
        for (DebtRecord debt : debtRecordService.lambdaQuery()
                .eq(DebtRecord::getUserId, order.getUserId())
                .eq(DebtRecord::getCustomerId, order.getCustomerId())
                .in(DebtRecord::getStatus, Arrays.asList("UNSETTLED", "PARTIAL"))
                .orderByAsc(DebtRecord::getCreateTime)
                .list()) {
            if (debt.getOrderId() == null) {
                continue;
            }
            SaleOrder target = orderMap.get(debt.getOrderId());
            if (target == null) {
                target = saleOrderService.getById(debt.getOrderId());
                if (target == null) {
                    continue;
                }
                orderMap.put(target.getId(), target);
            }
            if (!"进行中".equals(target.getStatus())) {
                continue;
            }
            BigDecimal settled = debt.getSettledAmount() != null ? debt.getSettledAmount() : BigDecimal.ZERO;
            if (debt.getAmount().subtract(settled).compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            activeDebts.add(debt);
        }

        // 3. 目标订单里每个商品编号对应的金额
        Map<Long, Map<String, BigDecimal>> orderProductAmount = new HashMap<>();
        for (DebtRecord debt : activeDebts) {
            Long orderId = debt.getOrderId();
            if (orderProductAmount.containsKey(orderId)) {
                continue;
            }
            Map<String, BigDecimal> productMap = new HashMap<>();
            for (SaleOrderItem item : saleOrderItemService.lambdaQuery()
                    .eq(SaleOrderItem::getOrderId, orderId).list()) {
                String code = item.getProductCode() != null ? item.getProductCode().trim() : "";
                BigDecimal amount = item.getAmount() != null ? item.getAmount() : BigDecimal.ZERO;
                if (amount.compareTo(BigDecimal.ZERO) > 0) {
                    productMap.merge(code, amount, BigDecimal::add);
                }
            }
            orderProductAmount.put(orderId, productMap);
        }

        RepaymentRecord offset = new RepaymentRecord();
        offset.setUserId(order.getUserId());
        offset.setCustomerId(order.getCustomerId());
        offset.setAmount(refundAmount);
        offset.setPaymentMethod("退单抵扣");
        offset.setRemark(REFUND_OFFSET_PREFIX + order.getOrderNo());
        offset.setRepaymentDate(order.getOrderDate() != null ? order.getOrderDate() : LocalDate.now());
        offset.setCreateTime(LocalDateTime.now());
        repaymentRecordService.save(offset);

        // 每个目标订单还剩多少可抵扣
        Map<Long, BigDecimal> orderRemaining = new HashMap<>();
        for (DebtRecord debt : activeDebts) {
            BigDecimal settled = debt.getSettledAmount() != null ? debt.getSettledAmount() : BigDecimal.ZERO;
            orderRemaining.put(debt.getOrderId(), debt.getAmount().subtract(settled));
        }
        Map<Long, BigDecimal> allocation = new java.util.LinkedHashMap<>();

        // 4. 第一轮：按相同商品编号抵扣（订单时间从早到晚）
        BigDecimal remainingAfterProduct = BigDecimal.ZERO;
        for (Map.Entry<String, BigDecimal> entry : refundByProduct.entrySet()) {
            String code = entry.getKey();
            BigDecimal rem = entry.getValue();
            if (code.isEmpty()) {
                remainingAfterProduct = remainingAfterProduct.add(rem);
                continue;
            }
            for (DebtRecord debt : activeDebts) {
                if (rem.compareTo(BigDecimal.ZERO) <= 0) {
                    break;
                }
                BigDecimal available = orderRemaining.getOrDefault(debt.getOrderId(), BigDecimal.ZERO);
                BigDecimal lineAmount = orderProductAmount
                        .getOrDefault(debt.getOrderId(), Map.of())
                        .getOrDefault(code, BigDecimal.ZERO);
                if (available.compareTo(BigDecimal.ZERO) <= 0 || lineAmount.compareTo(BigDecimal.ZERO) <= 0) {
                    continue;
                }
                BigDecimal take = available.min(lineAmount).min(rem);
                if (take.compareTo(BigDecimal.ZERO) <= 0) {
                    continue;
                }
                allocation.merge(debt.getId(), take, BigDecimal::add);
                orderRemaining.put(debt.getOrderId(), available.subtract(take));
                rem = rem.subtract(take);
            }
            remainingAfterProduct = remainingAfterProduct.add(rem);
        }

        // 5. 第二轮：商品都抵完还有剩余，按最早订单的剩余欠款金额继续抵扣
        for (DebtRecord debt : activeDebts) {
            if (remainingAfterProduct.compareTo(BigDecimal.ZERO) <= 0) {
                break;
            }
            BigDecimal available = orderRemaining.getOrDefault(debt.getOrderId(), BigDecimal.ZERO);
            if (available.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            BigDecimal take = available.min(remainingAfterProduct);
            if (take.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            allocation.merge(debt.getId(), take, BigDecimal::add);
            orderRemaining.put(debt.getOrderId(), available.subtract(take));
            remainingAfterProduct = remainingAfterProduct.subtract(take);
        }

        // 6. 写入核销明细、欠款记录，同时把对应订单的欠款结算掉（与还款操作一致）
        for (DebtRecord debt : activeDebts) {
            BigDecimal take = allocation.get(debt.getId());
            if (take == null || take.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            BigDecimal settled = debt.getSettledAmount() != null ? debt.getSettledAmount() : BigDecimal.ZERO;
            BigDecimal newSettled = settled.add(take);
            debt.setSettledAmount(newSettled);
            debt.setStatus(newSettled.compareTo(debt.getAmount()) >= 0 ? "SETTLED" : "PARTIAL");
            debtRecordService.updateById(debt);

            DebtRepayment link = new DebtRepayment();
            link.setDebtId(debt.getId());
            link.setRepaymentId(offset.getId());
            link.setAmount(take);
            link.setCreateTime(LocalDateTime.now());
            debtRepaymentService.save(link);

            settleTargetOrder(debt, take);
        }
        syncUserCustomerDebt(order.getUserId(), order.getCustomerId());
    }

    /**
     * 退单抵扣落到具体订单：同步该订单的已收款、本次欠款、状态（与还款操作一致）
     */
    private void settleTargetOrder(DebtRecord debt, BigDecimal amount) {
        if (debt.getOrderId() == null) {
            return;
        }
        SaleOrder target = saleOrderService.getById(debt.getOrderId());
        if (target == null) {
            return;
        }
        BigDecimal received = target.getReceivedAmount() != null ? target.getReceivedAmount() : BigDecimal.ZERO;
        BigDecimal receivable = target.getReceivableAmount() != null ? target.getReceivableAmount() : BigDecimal.ZERO;
        received = received.add(amount);
        target.setReceivedAmount(received);
        target.setCurrentDebt(receivable.subtract(received));
        if (target.getCurrentDebt().compareTo(BigDecimal.ZERO) <= 0 && "进行中".equals(target.getStatus())) {
            target.setStatus("已完成");
        }
        target.setUpdateTime(LocalDateTime.now());
        saleOrderService.updateById(target);
    }

    /**
     * 回退某张退单已经做的抵扣（作废退单或修改退单前调用）
     */
    private void cancelRefundOffset(Long userId, String orderNo) {
        if (orderNo == null || orderNo.isBlank()) {
            return;
        }
        RepaymentRecord offset = repaymentRecordService.lambdaQuery()
                .eq(RepaymentRecord::getUserId, userId)
                .eq(RepaymentRecord::getRemark, REFUND_OFFSET_PREFIX + orderNo)
                .one();
        if (offset == null) {
            return;
        }
        List<DebtRepayment> links = debtRepaymentService.lambdaQuery()
                .eq(DebtRepayment::getRepaymentId, offset.getId())
                .list();
        for (DebtRepayment link : links) {
            DebtRecord debt = debtRecordService.getById(link.getDebtId());
            if (debt != null) {
                BigDecimal settled = debt.getSettledAmount() != null ? debt.getSettledAmount() : BigDecimal.ZERO;
                BigDecimal newSettled = settled.subtract(link.getAmount()).max(BigDecimal.ZERO);
                debt.setSettledAmount(newSettled);
                if (newSettled.compareTo(BigDecimal.ZERO) <= 0) {
                    debt.setStatus("UNSETTLED");
                } else if (newSettled.compareTo(debt.getAmount()) >= 0) {
                    debt.setStatus("SETTLED");
                } else {
                    debt.setStatus("PARTIAL");
                }
                debtRecordService.updateById(debt);
                // 回退目标订单的已收款/本次欠款/状态
                if (debt.getOrderId() != null) {
                    SaleOrder target = saleOrderService.getById(debt.getOrderId());
                    if (target != null) {
                        BigDecimal received = target.getReceivedAmount() != null ? target.getReceivedAmount() : BigDecimal.ZERO;
                        BigDecimal newReceived = received.subtract(link.getAmount()).max(BigDecimal.ZERO);
                        BigDecimal receivable = target.getReceivableAmount() != null ? target.getReceivableAmount() : BigDecimal.ZERO;
                        target.setReceivedAmount(newReceived);
                        target.setCurrentDebt(receivable.subtract(newReceived));
                        if ("已完成".equals(target.getStatus())
                                && target.getCurrentDebt().compareTo(BigDecimal.ZERO) > 0) {
                            target.setStatus("进行中");
                        }
                        target.setUpdateTime(LocalDateTime.now());
                        saleOrderService.updateById(target);
                    }
                }
            }
            debtRepaymentService.removeById(link.getId());
        }
        repaymentRecordService.removeById(offset.getId());
        syncUserCustomerDebt(userId, offset.getCustomerId());
    }

    /**
     * 从 debt_record 实时计算并同步 user_customer 的欠款金额
     * 说明: 每次欠款变动后调用，确保 user_customer.debt_amount 与实际欠款一致
     */
    private void syncUserCustomerDebt(Long userId, Long customerId) {
        List<DebtRecord> debts = debtRecordService.lambdaQuery()
                .eq(DebtRecord::getUserId, userId)
                .eq(DebtRecord::getCustomerId, customerId)
                .in(DebtRecord::getStatus, Arrays.asList("UNSETTLED", "PARTIAL"))
                .list();

        BigDecimal totalUnsettled = debts.stream()
                .map(d -> d.getAmount().subtract(
                        d.getSettledAmount() != null ? d.getSettledAmount() : BigDecimal.ZERO))
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        UserCustomer uc = userCustomerService.lambdaQuery()
                .eq(UserCustomer::getUserId, userId)
                .eq(UserCustomer::getCustomerId, customerId)
                .one();

        if (uc == null) {
            uc = new UserCustomer();
            uc.setUserId(userId);
            uc.setCustomerId(customerId);
            uc.setDebtAmount(totalUnsettled);
            userCustomerService.save(uc);
        } else {
            uc.setDebtAmount(totalUnsettled);
            userCustomerService.updateById(uc);
        }
    }

    @PostMapping
    public Result<Map<String, Object>> saveOrder(@RequestBody SaleOrder order, HttpServletRequest request) {
        if (!isCustomerLinked(order.getCustomerId(), request)) {
            return Result.error("无权为该客户创建订单");
        }

        Long userId = getCurrentUserId(request);
        order.setUserId(userId);

        BigDecimal receivableAmount = order.getReceivableAmount() != null ? order.getReceivableAmount() : BigDecimal.ZERO;
        BigDecimal receivedAmount = order.getReceivedAmount() != null ? order.getReceivedAmount() : BigDecimal.ZERO;
        BigDecimal currentDebt = order.getCurrentDebt() != null ? order.getCurrentDebt() : BigDecimal.ZERO;

        // 验证：receivedAmount + currentDebt = receivableAmount
        if (receivedAmount.add(currentDebt).compareTo(receivableAmount) != 0) {
            return Result.error("本次收款 + 本次欠款 必须等于 应收金额");
        }

        // 退单校验：退单金额不能超过客户当前欠款（没有欠款不能开退单）
        String refundError = checkRefundAmount(userId, order.getCustomerId(), order.getOrderNo(), receivableAmount, receivedAmount);
        if (refundError != null) {
            return Result.error(refundError);
        }

        // 单价填负数即为退单：订单类型标记为退单，单据备注也标记为退单
        boolean isRefund = receivableAmount.compareTo(BigDecimal.ZERO) < 0;
        order.setOrderType(isRefund ? "退单" : "订单");
        if (isRefund) {
            order.setRemark(markRefundRemark(order.getRemark()));
        }

        // 本次欠款 = 应收 - 本次收款：0 表示当场结清，正数表示赊账欠款，负数表示退单抵扣
        if (currentDebt.compareTo(BigDecimal.ZERO) <= 0) {
            order.setStatus("已完成");
        } else {
            order.setStatus("进行中");
        }

        order.setCreateTime(LocalDateTime.now());
        order.setUpdateTime(LocalDateTime.now());
        boolean saved = saleOrderService.save(order);
        if (!saved) {
            return Result.error("保存订单失败");
        }

        // 欠款为正：生成一条欠款记录（amount=应收金额，settledAmount=已收款）
        // 欠款为负（退单）：不生成欠款记录，直接把退单金额抵扣到客户已有欠款上
        if (currentDebt.compareTo(BigDecimal.ZERO) > 0) {
            long existingCount = debtRecordService.lambdaQuery()
                    .eq(DebtRecord::getOrderId, order.getId())
                    .count();
            if (existingCount == 0) {
                DebtRecord debt = new DebtRecord();
                debt.setUserId(userId);
                debt.setCustomerId(order.getCustomerId());
                debt.setOrderId(order.getId());
                debt.setOrderNo(order.getOrderNo());
                debt.setAmount(receivableAmount);
                debt.setSettledAmount(receivedAmount);
                debt.setStatus(receivedAmount.compareTo(BigDecimal.ZERO) > 0 ? "PARTIAL" : "UNSETTLED");
                debt.setRemark("订单欠款，收款方式：" + (order.getPaymentMethod() != null ? order.getPaymentMethod() : "未知"));
                debt.setCreateTime(LocalDateTime.now());
                debtRecordService.save(debt);
            }
            syncUserCustomerDebt(userId, order.getCustomerId());
        } else if (currentDebt.compareTo(BigDecimal.ZERO) < 0) {
            applyRefundOffset(order, currentDebt.negate());
        }

        Map<String, Object> result = new HashMap<>();
        result.put("orderId", order.getId());
        result.put("orderNo", order.getOrderNo());
        return Result.success(result);
    }

    @DeleteMapping("/{id}")
    public Result<Boolean> deleteOrder(@PathVariable Long id) {
        return Result.success(saleOrderService.removeById(id));
    }

    /**
     * 修改订单（一个订单最多一条欠款记录，直接同步）
     */
    @PutMapping
    public Result<Boolean> updateOrder(@RequestBody SaleOrder order, HttpServletRequest request) {
        SaleOrder oldOrder = saleOrderService.getById(order.getId());
        if (oldOrder == null) {
            return Result.error("订单不存在");
        }
        if (!isOrderOwner(oldOrder, request)) {
            return Result.error("无权修改该订单");
        }
        if ("已作废".equals(oldOrder.getStatus())) {
            return Result.error("已作废的订单不能修改");
        }

        Long userId = getCurrentUserId(request);

        BigDecimal receivableAmount = order.getReceivableAmount() != null ? order.getReceivableAmount() : BigDecimal.ZERO;
        BigDecimal receivedAmount = order.getReceivedAmount() != null ? order.getReceivedAmount() : BigDecimal.ZERO;
        BigDecimal currentDebt = order.getCurrentDebt() != null ? order.getCurrentDebt() : BigDecimal.ZERO;

        // 验证金额关系
        if (receivedAmount.add(currentDebt).compareTo(receivableAmount) != 0) {
            return Result.error("本次收款 + 本次欠款 必须等于 应收金额");
        }

        // 不允许修改本次收款
        BigDecimal oldReceivedAmount = oldOrder.getReceivedAmount() != null ? oldOrder.getReceivedAmount() : BigDecimal.ZERO;
        if (receivedAmount.compareTo(oldReceivedAmount) != 0) {
            return Result.error("修改订单时不允许修改本次收款");
        }

        // 退单校验：退单金额不能超过客户当前欠款（本单已抵扣的部分可重新使用）
        String refundError = checkRefundAmount(userId, order.getCustomerId(), oldOrder.getOrderNo(), receivableAmount, receivedAmount);
        if (refundError != null) {
            return Result.error(refundError);
        }

        // 单价填负数即为退单：订单类型标记为退单，单据备注也标记为退单
        boolean isRefund = receivableAmount.compareTo(BigDecimal.ZERO) < 0;
        order.setOrderType(isRefund ? "退单" : "订单");
        if (isRefund) {
            order.setRemark(markRefundRemark(order.getRemark()));
        }

        // 修改退单：先回退旧的抵扣，再按新金额重新抵扣
        cancelRefundOffset(userId, oldOrder.getOrderNo());

        // order_no 是 UNIQUE，不能更新
        order.setOrderNo(null);
        order.setUpdateTime(LocalDateTime.now());
        boolean updated = saleOrderService.updateById(order);
        if (!updated) {
            return Result.error("更新订单失败");
        }

        // 同步欠款记录：一个订单最多一条（退单欠款为负数，同样需要同步以抵扣欠款）
        DebtRecord existingDebt = debtRecordService.lambdaQuery()
                .eq(DebtRecord::getOrderId, order.getId())
                .one();

        if (currentDebt.compareTo(BigDecimal.ZERO) > 0) {
            if (existingDebt != null) {
                existingDebt.setAmount(receivableAmount);
                existingDebt.setSettledAmount(receivedAmount);
                existingDebt.setStatus(receivedAmount.compareTo(BigDecimal.ZERO) > 0 ? "PARTIAL" : "UNSETTLED");
                debtRecordService.updateById(existingDebt);
            } else {
                DebtRecord debt = new DebtRecord();
                debt.setUserId(userId);
                debt.setCustomerId(order.getCustomerId());
                debt.setOrderId(order.getId());
                debt.setOrderNo(oldOrder.getOrderNo());
                debt.setAmount(receivableAmount);
                debt.setSettledAmount(receivedAmount);
                debt.setStatus(receivedAmount.compareTo(BigDecimal.ZERO) > 0 ? "PARTIAL" : "UNSETTLED");
                debt.setRemark("订单修改，新增欠款");
                debt.setCreateTime(LocalDateTime.now());
                debtRecordService.save(debt);
            }
            syncUserCustomerDebt(userId, order.getCustomerId());
        } else if (currentDebt.compareTo(BigDecimal.ZERO) < 0) {
            // 退单：不生成欠款记录，直接抵扣客户欠款
            SaleOrder refundOrder = new SaleOrder();
            refundOrder.setUserId(userId);
            refundOrder.setCustomerId(order.getCustomerId());
            refundOrder.setOrderNo(oldOrder.getOrderNo());
            refundOrder.setOrderDate(order.getOrderDate() != null ? order.getOrderDate() : oldOrder.getOrderDate());
            applyRefundOffset(refundOrder, currentDebt.negate());
        } else {
            if (existingDebt != null && !"SETTLED".equals(existingDebt.getStatus())) {
                existingDebt.setSettledAmount(existingDebt.getAmount());
                existingDebt.setStatus("SETTLED");
                debtRecordService.updateById(existingDebt);
                syncUserCustomerDebt(userId, order.getCustomerId());
            }
        }

        return Result.success(true);
    }

    @GetMapping("/{id}")
    public Result<SaleOrder> getOrderById(@PathVariable Long id, HttpServletRequest request) {
        SaleOrder order = saleOrderService.getById(id);
        if (order == null) {
            return Result.error("订单不存在");
        }
        if (!isOrderOwner(order, request)) {
            return Result.error("无权查看该订单");
        }
        return Result.success(order);
    }

    @GetMapping("/detail/{id}")
    public Result<Map<String, Object>> getOrderDetail(@PathVariable Long id, HttpServletRequest request) {
        SaleOrder order = saleOrderService.getById(id);
        if (order == null) {
            return Result.error("订单不存在");
        }
        if (!isOrderOwner(order, request)) {
            return Result.error("无权查看该订单");
        }
        List<SaleOrderItem> items = saleOrderItemService.lambdaQuery()
                .eq(SaleOrderItem::getOrderId, id)
                .orderByAsc(SaleOrderItem::getSeqNo)
                .list();

        Customer customer = customerService.getById(order.getCustomerId());

        Map<String, Object> result = new HashMap<>();
        result.put("order", order);
        result.put("items", items);
        result.put("customerName", customer != null ? customer.getCustomerName() : "");
        result.put("customerAddress", customer != null ? customer.getAddress() : "");
        result.put("customerContact", customer != null ? customer.getContactName() : "");
        result.put("customerPhone", customer != null ? customer.getPhone() : "");
        result.put("customerCoreProduct", customer != null ? customer.getCoreProduct() : "");
        result.put("customerTotalDebt", getUserCustomerDebt(getCurrentUserId(request), order.getCustomerId()));
        return Result.success(result);
    }

    @GetMapping
    public Result<List<SaleOrder>> listOrders(HttpServletRequest request) {
        Long userId = getCurrentUserId(request);
        List<SaleOrder> list = saleOrderService.lambdaQuery()
                .eq(SaleOrder::getUserId, userId)
                .orderByDesc(SaleOrder::getCreateTime)
                .list();
        return Result.success(list);
    }

    /**
     * 分页条件查询订单列表（MyBatis-Plus 标准分页）
     * 支持多选查询：customerId、paymentMethod、status 可传入逗号分隔的多个值
     */
    @GetMapping("/page")
    public Result<Map<String, Object>> pageOrders(
            @RequestParam(defaultValue = "1") Integer pageNum,
            @RequestParam(defaultValue = "10") Integer pageSize,
            @RequestParam(required = false) String customerName,
            @RequestParam(required = false) String paymentMethod,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String orderType,
            @RequestParam(required = false) String orderDateStart,
            @RequestParam(required = false) String orderDateEnd,
            @RequestParam(defaultValue = "createTime") String sortField,
            @RequestParam(defaultValue = "desc") String sortOrder,
            HttpServletRequest request) {

        Long userId = getCurrentUserId(request);
        LambdaQueryWrapper<SaleOrder> wrapper = buildOrderQuery(userId, customerName, paymentMethod, status, orderType,
                orderDateStart, orderDateEnd, sortField, sortOrder);
        if (wrapper == null) {
            // 客户名称筛选没有匹配的客户，返回空结果
            Map<String, Object> empty = new HashMap<>();
            empty.put("list", List.of());
            empty.put("total", 0L);
            empty.put("pages", 0L);
            return Result.success(empty);
        }

        IPage<SaleOrder> resultPage = saleOrderService.page(new Page<>(pageNum, pageSize), wrapper);

        Map<String, Object> result = new HashMap<>();
        result.put("list", resultPage.getRecords());
        result.put("total", resultPage.getTotal());
        result.put("pages", resultPage.getPages());
        result.put("current", resultPage.getCurrent());
        result.put("size", resultPage.getSize());
        return Result.success(result);
    }

    /** 订单导出可选字段（按导出列顺序） */
    private static final Map<String, String> EXPORT_COLUMNS = new java.util.LinkedHashMap<>();
    static {
        EXPORT_COLUMNS.put("orderNo", "单据编号");
        EXPORT_COLUMNS.put("customer", "客户");
        EXPORT_COLUMNS.put("salesPerson", "销售人员");
        EXPORT_COLUMNS.put("orderDate", "单据日期");
        EXPORT_COLUMNS.put("deliveryDate", "交货日期");
        EXPORT_COLUMNS.put("product", "商品");
        EXPORT_COLUMNS.put("color", "颜色");
        EXPORT_COLUMNS.put("size", "尺寸");
        EXPORT_COLUMNS.put("yard", "码数");
        EXPORT_COLUMNS.put("unit", "单位");
        EXPORT_COLUMNS.put("quantity", "数量");
        EXPORT_COLUMNS.put("unitPrice", "单价");
        EXPORT_COLUMNS.put("amount", "小计");
        EXPORT_COLUMNS.put("totalAmount", "合计金额");
        EXPORT_COLUMNS.put("receivedAmount", "已收款");
        EXPORT_COLUMNS.put("currentDebt", "本单欠款");
        EXPORT_COLUMNS.put("paymentMethod", "收款方式");
        EXPORT_COLUMNS.put("orderType", "订单类型");
        EXPORT_COLUMNS.put("status", "状态");
        EXPORT_COLUMNS.put("remark", "备注");
        EXPORT_COLUMNS.put("createTime", "创建时间");
    }

    /** 商品明细字段（每个商品一行，可成组） */
    private static final List<String> EXPORT_ITEM_COLUMNS = List.of(
            "product", "color", "size", "yard", "unit", "quantity", "unitPrice", "amount");

    private static final Map<String, Integer> EXPORT_COLUMN_WIDTHS = Map.ofEntries(
            Map.entry("orderNo", 24), Map.entry("customer", 18), Map.entry("salesPerson", 12),
            Map.entry("orderDate", 12), Map.entry("deliveryDate", 12), Map.entry("product", 16),
            Map.entry("color", 8), Map.entry("size", 14), Map.entry("yard", 8), Map.entry("unit", 8),
            Map.entry("quantity", 10), Map.entry("unitPrice", 10), Map.entry("amount", 12),
            Map.entry("totalAmount", 13), Map.entry("receivedAmount", 11), Map.entry("currentDebt", 12),
            Map.entry("paymentMethod", 10), Map.entry("orderType", 10), Map.entry("status", 10), Map.entry("remark", 24),
            Map.entry("createTime", 20));

    private static final java.util.Set<String> EXPORT_CENTER_COLUMNS = java.util.Set.of(
            "salesPerson", "orderDate", "deliveryDate", "unit", "paymentMethod", "orderType", "status", "createTime");

    private static final java.util.Set<String> EXPORT_RIGHT_COLUMNS = java.util.Set.of(
            "quantity", "unitPrice", "amount", "totalAmount", "receivedAmount", "currentDebt");

    private static final DateTimeFormatter EXPORT_DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /**
     * 导出订单列表（Excel）
     * 与 /page 使用完全相同的查询条件，不分页；导出字段由 columns 指定（逗号分隔，不传导出全部）
     */
    @GetMapping("/export")
    public void exportOrders(
            @RequestParam(required = false) String customerName,
            @RequestParam(required = false) String paymentMethod,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String orderType,
            @RequestParam(required = false) String orderDateStart,
            @RequestParam(required = false) String orderDateEnd,
            @RequestParam(defaultValue = "createTime") String sortField,
            @RequestParam(defaultValue = "desc") String sortOrder,
            @RequestParam(required = false) String columns,
            HttpServletRequest request,
            HttpServletResponse response) throws IOException {

        Long userId = getCurrentUserId(request);
        LambdaQueryWrapper<SaleOrder> wrapper = buildOrderQuery(userId, customerName, paymentMethod, status, orderType,
                orderDateStart, orderDateEnd, sortField, sortOrder);
        List<SaleOrder> orders = wrapper == null ? List.of() : saleOrderService.list(wrapper);

        Map<Long, String> customerNames = buildCustomerNameMap(
                orders.stream().map(SaleOrder::getCustomerId).collect(Collectors.toList()));

        // 选中字段：按固定顺序，未指定或全部无效时导出全部
        List<String> selected = new ArrayList<>();
        if (columns != null && !columns.isBlank()) {
            java.util.Set<String> wanted = Arrays.stream(columns.split(","))
                    .map(String::trim).filter(s -> !s.isEmpty()).collect(Collectors.toSet());
            for (String key : EXPORT_COLUMNS.keySet()) {
                if (wanted.contains(key)) {
                    selected.add(key);
                }
            }
        }
        if (selected.isEmpty()) {
            selected.addAll(EXPORT_COLUMNS.keySet());
        }

        // 拆成「明细组之前 / 明细字段 / 明细组之后」，明细字段连续成组
        List<String> beforeKeys = new ArrayList<>();
        List<String> itemKeys = new ArrayList<>();
        List<String> afterKeys = new ArrayList<>();
        for (String key : selected) {
            if (EXPORT_ITEM_COLUMNS.contains(key)) {
                itemKeys.add(key);
            } else if (itemKeys.isEmpty()) {
                beforeKeys.add(key);
            } else {
                afterKeys.add(key);
            }
        }
        List<String> exportKeys = new ArrayList<>();
        exportKeys.addAll(beforeKeys);
        exportKeys.addAll(itemKeys);
        exportKeys.addAll(afterKeys);

        boolean groupItems = itemKeys.size() >= 2;   // 两个以上明细字段才用「商品明细」分组
        boolean twoHeaderRows = !itemKeys.isEmpty(); // 没有明细字段时表头只占一行

        // 表头：明细组的第一行是分组名，第二行是字段名；其余字段上下合并
        Object[] headerTop = new Object[exportKeys.size()];
        Object[] headerSub = new Object[exportKeys.size()];
        List<int[]> merges = new ArrayList<>();
        for (int i = 0; i < exportKeys.size(); i++) {
            String key = exportKeys.get(i);
            boolean isItem = EXPORT_ITEM_COLUMNS.contains(key);
            if (isItem && groupItems) {
                if (i == beforeKeys.size()) {
                    headerTop[i] = "商品明细";
                }
                headerSub[i] = EXPORT_COLUMNS.get(key);
            } else {
                headerTop[i] = EXPORT_COLUMNS.get(key);
                if (twoHeaderRows) {
                    merges.add(new int[]{0, 1, i, i});
                }
            }
        }
        if (groupItems) {
            merges.add(new int[]{0, 0, beforeKeys.size(), beforeKeys.size() + itemKeys.size() - 1});
        }

        // 明细按订单分组（单据内按序号排序）
        Map<Long, List<SaleOrderItem>> itemsByOrder = new HashMap<>();
        if (!orders.isEmpty()) {
            List<SaleOrderItem> items = saleOrderItemService.lambdaQuery()
                    .in(SaleOrderItem::getOrderId, orders.stream().map(SaleOrder::getId).toList())
                    .orderByAsc(SaleOrderItem::getSeqNo)
                    .list();
            for (SaleOrderItem item : items) {
                itemsByOrder.computeIfAbsent(item.getOrderId(), k -> new ArrayList<>()).add(item);
            }
        }

        // 一个订单占多行（每个商品一行），订单级字段纵向合并成一格
        List<Object[]> rows = new ArrayList<>();
        for (SaleOrder order : orders) {
            List<SaleOrderItem> items = itemsByOrder.getOrDefault(order.getId(), List.of());
            int itemCount = itemKeys.isEmpty() ? 1 : Math.max(items.size(), 1);
            int startRow = rows.size() + (twoHeaderRows ? 2 : 1);
            for (int i = 0; i < itemCount; i++) {
                Object[] row = new Object[exportKeys.size()];
                SaleOrderItem item = i < items.size() ? items.get(i) : null;
                boolean first = i == 0;
                for (int c = 0; c < exportKeys.size(); c++) {
                    String key = exportKeys.get(c);
                    boolean isItem = EXPORT_ITEM_COLUMNS.contains(key);
                    row[c] = (isItem || first) ? exportCellValue(key, order, item, customerNames) : null;
                }
                rows.add(row);
            }
            if (itemCount > 1) {
                for (int c = 0; c < exportKeys.size(); c++) {
                    if (EXPORT_ITEM_COLUMNS.contains(exportKeys.get(c))) {
                        continue;
                    }
                    merges.add(new int[]{startRow, startRow + itemCount - 1, c, c});
                }
            }
        }

        int[] widths = new int[exportKeys.size()];
        String[] aligns = new String[exportKeys.size()];
        for (int i = 0; i < exportKeys.size(); i++) {
            String key = exportKeys.get(i);
            widths[i] = EXPORT_COLUMN_WIDTHS.getOrDefault(key, 14);
            aligns[i] = EXPORT_CENTER_COLUMNS.contains(key) ? ExcelUtil.ALIGN_CENTER
                    : EXPORT_RIGHT_COLUMNS.contains(key) ? ExcelUtil.ALIGN_RIGHT
                    : ExcelUtil.ALIGN_LEFT;
        }

        List<Object[]> headerRows = new ArrayList<>();
        headerRows.add(headerTop);
        if (twoHeaderRows) {
            headerRows.add(headerSub);
        }
        downloadExcel(response, "订单列表", headerRows, rows, merges, widths, aligns);
    }

    /** 取某个导出字段的值 */
    private Object exportCellValue(String key, SaleOrder order, SaleOrderItem item, Map<Long, String> customerNames) {
        switch (key) {
            case "orderNo": return order.getOrderNo();
            case "customer": return customerNames.getOrDefault(order.getCustomerId(), "");
            case "salesPerson": return order.getSalesPerson();
            case "orderDate": return order.getOrderDate() != null ? order.getOrderDate().toString() : "";
            case "deliveryDate": return order.getDeliveryDate() != null ? order.getDeliveryDate().toString() : "";
            case "totalAmount": return order.getTotalAmount();
            case "receivedAmount": return order.getReceivedAmount();
            case "currentDebt": return order.getCurrentDebt();
            case "paymentMethod": return order.getPaymentMethod();
            case "orderType": return order.getOrderType();
            case "status": return order.getStatus();
            case "remark": return order.getRemark();
            case "createTime":
                return order.getCreateTime() != null ? order.getCreateTime().format(EXPORT_DATE_TIME) : "";
            default:
                break;
        }
        if (item == null) {
            return null;
        }
        switch (key) {
            case "product": return item.getProductName();
            case "unit": return item.getUnit();
            case "quantity": return item.getQuantity();
            case "unitPrice": return item.getUnitPrice();
            case "amount": return item.getAmount();
            default:
                break;
        }
        String[] spec = item.getSpecification() != null ? item.getSpecification().split(";", -1) : new String[0];
        if ("color".equals(key)) return spec.length > 0 ? spec[0] : "";
        if ("size".equals(key)) return spec.length > 1 ? spec[1] : "";
        if ("yard".equals(key)) return spec.length > 2 ? spec[2] : "";
        return null;
    }

    /**
     * 订单列表与导出共用的查询条件
     *
     * @return 查询条件；客户名称筛选不到任何客户时返回 null（结果为空）
     */
    private LambdaQueryWrapper<SaleOrder> buildOrderQuery(Long userId, String customerName, String paymentMethod,
                                                          String status, String orderType, String orderDateStart, String orderDateEnd,
                                                          String sortField, String sortOrder) {
        LambdaQueryWrapper<SaleOrder> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(SaleOrder::getUserId, userId);

        if (customerName != null && !customerName.isBlank()) {
            List<Long> matchedCustomerIds = customerService.lambdaQuery()
                    .like(Customer::getCustomerName, customerName)
                    .list()
                    .stream()
                    .map(Customer::getId)
                    .collect(Collectors.toList());
            if (matchedCustomerIds.isEmpty()) {
                return null;
            }
            wrapper.in(SaleOrder::getCustomerId, matchedCustomerIds);
        }

        if (paymentMethod != null && !paymentMethod.isEmpty()) {
            List<String> paymentMethodList = Arrays.stream(paymentMethod.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .collect(Collectors.toList());
            if (!paymentMethodList.isEmpty()) {
                wrapper.in(SaleOrder::getPaymentMethod, paymentMethodList);
            }
        }

        if (status != null && !status.isEmpty()) {
            List<String> statusList = Arrays.stream(status.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .collect(Collectors.toList());
            if (!statusList.isEmpty()) {
                wrapper.in(SaleOrder::getStatus, statusList);
            }
        }

        // 订单类型多选：订单 / 退单
        if (orderType != null && !orderType.isEmpty()) {
            List<String> orderTypeList = Arrays.stream(orderType.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .collect(Collectors.toList());
            if (!orderTypeList.isEmpty()) {
                wrapper.in(SaleOrder::getOrderType, orderTypeList);
            }
        }

        if (orderDateStart != null && !orderDateStart.isEmpty()) {
            wrapper.ge(SaleOrder::getOrderDate, LocalDate.parse(orderDateStart));
        }
        if (orderDateEnd != null && !orderDateEnd.isEmpty()) {
            wrapper.le(SaleOrder::getOrderDate, LocalDate.parse(orderDateEnd));
        }

        boolean asc = "asc".equalsIgnoreCase(sortOrder);
        if ("orderDate".equals(sortField)) {
            if (asc) wrapper.orderByAsc(SaleOrder::getOrderDate);
            else wrapper.orderByDesc(SaleOrder::getOrderDate);
        } else {
            if (asc) wrapper.orderByAsc(SaleOrder::getCreateTime);
            else wrapper.orderByDesc(SaleOrder::getCreateTime);
        }
        return wrapper;
    }

    /** 客户ID → 客户名称 */
    private Map<Long, String> buildCustomerNameMap(List<Long> customerIds) {
        List<Long> ids = customerIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return new HashMap<>();
        }
        return customerService.listByIds(ids).stream()
                .collect(Collectors.toMap(Customer::getId,
                        c -> c.getCustomerName() != null ? c.getCustomerName() : "", (a, b) -> a));
    }

    /** 把数据写成 xlsx 直接下载（单行表头 + 列宽/对齐） */
    private void downloadExcel(HttpServletResponse response, String baseName,
                               String[] headers, List<Object[]> rows,
                               int[] widths, String[] aligns) throws IOException {
        List<Object[]> headerRows = new ArrayList<>();
        headerRows.add(headers);
        downloadExcel(response, baseName, headerRows, rows, List.of(), widths, aligns);
    }

    /** 把数据写成 xlsx 直接下载（多行表头 + 合并单元格 + 列宽/对齐） */
    private void downloadExcel(HttpServletResponse response, String baseName,
                               List<Object[]> headerRows, List<Object[]> rows, List<int[]> merges,
                               int[] widths, String[] aligns) throws IOException {
        writeXlsx(response, baseName, ExcelUtil.build(baseName, headerRows, rows, merges, widths, aligns));
    }

    /** 写回浏览器下载 */
    private void writeXlsx(HttpServletResponse response, String baseName, byte[] data) throws IOException {
        String fileName = baseName + "_" + LocalDate.now() + ".xlsx";
        String encoded = URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20");
        response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        response.setHeader("Content-Disposition", "attachment; filename*=UTF-8''" + encoded);
        response.setContentLength(data.length);
        response.getOutputStream().write(data);
        response.getOutputStream().flush();
    }

    /**
     * 作废订单：找到对应欠款记录并结清，备注标明结清方式为作废订单
     */
    @PutMapping("/cancel/{id}")
    public Result<Boolean> cancelOrder(@PathVariable Long id, HttpServletRequest request) {
        SaleOrder order = saleOrderService.getById(id);
        if (order == null) {
            return Result.error("订单不存在");
        }
        if (!isOrderOwner(order, request)) {
            return Result.error("无权操作该订单");
        }
        if ("已作废".equals(order.getStatus())) {
            return Result.error("该订单已作废");
        }

        order.setStatus("已作废");
        order.setUpdateTime(LocalDateTime.now());
        saleOrderService.updateById(order);

        Long userId = getCurrentUserId(request);

        // 找到该订单的欠款记录（一对一），同步作废
        DebtRecord debt = debtRecordService.lambdaQuery()
                .eq(DebtRecord::getOrderId, id)
                .one();
        if (debt != null && !"SETTLED".equals(debt.getStatus()) && !"VOIDED".equals(debt.getStatus())) {
            debt.setStatus("VOIDED");
            String oldRemark = debt.getRemark() != null ? debt.getRemark() : "";
            debt.setRemark(oldRemark + "（结清方式：作废订单）");
            debtRecordService.updateById(debt);
            syncUserCustomerDebt(userId, order.getCustomerId());
        }

        // 作废退单：把已经抵扣出去的欠款还回去
        cancelRefundOffset(userId, order.getOrderNo());

        return Result.success(true);
    }

    @PostMapping("/item")
    public Result<Boolean> saveItem(@RequestBody SaleOrderItem item) {
        boolean saved = saleOrderItemService.save(item);
        if (saved) {
            reapplyRefundOffsetIfNeeded(item.getOrderId());
        }
        return Result.success(saved);
    }

    @PostMapping("/item/batch")
    public Result<Boolean> saveItemsBatch(@RequestBody List<SaleOrderItem> items) {
        boolean saved = saleOrderItemService.saveBatch(items);
        if (saved) {
            for (SaleOrderItem item : items) {
                reapplyRefundOffsetIfNeeded(item.getOrderId());
            }
        }
        return Result.success(saved);
    }

    /**
     * 退单的明细是下单后逐条保存的，明细变化后按最新明细重新计算一次抵扣
     * （非退单/欠款非负时不做任何处理）
     */
    private void reapplyRefundOffsetIfNeeded(Long orderId) {
        if (orderId == null) {
            return;
        }
        SaleOrder order = saleOrderService.getById(orderId);
        if (order == null || order.getCurrentDebt() == null
                || order.getCurrentDebt().compareTo(BigDecimal.ZERO) >= 0) {
            return;
        }
        applyRefundOffset(order, order.getCurrentDebt().negate());
    }

    /** 退单备注统一加上"退单"标记（不覆盖用户自己填的备注） */
    private String markRefundRemark(String remark) {
        String text = remark != null ? remark.trim() : "";
        if (text.startsWith("退单")) {
            return text;
        }
        return text.isEmpty() ? "退单" : "退单 " + text;
    }

    @DeleteMapping("/item/{id}")
    public Result<Boolean> deleteItem(@PathVariable Long id) {
        SaleOrderItem item = saleOrderItemService.getById(id);
        Long orderId = item != null ? item.getOrderId() : null;
        boolean removed = saleOrderItemService.removeById(id);
        if (removed) {
            reapplyRefundOffsetIfNeeded(orderId);
        }
        return Result.success(removed);
    }

    @GetMapping("/item/{orderId}")
    public Result<List<SaleOrderItem>> listItemsByOrderId(@PathVariable Long orderId) {
        return Result.success(saleOrderItemService.lambdaQuery()
                .eq(SaleOrderItem::getOrderId, orderId)
                .orderByAsc(SaleOrderItem::getSeqNo)
                .list());
    }

    @PostMapping("/debt")
    public Result<Boolean> saveDebt(@RequestBody DebtRecord debtRecord, HttpServletRequest request) {
        debtRecord.setUserId(getCurrentUserId(request));
        return Result.success(debtRecordService.save(debtRecord));
    }

    /**
     * 查询当前用户对指定客户的欠款记录
     */
    @GetMapping("/debt/{customerId}")
    public Result<List<DebtRecord>> listDebtsByCustomerId(@PathVariable Long customerId, HttpServletRequest request) {
        Long userId = getCurrentUserId(request);
        return Result.success(debtRecordService.lambdaQuery()
                .eq(DebtRecord::getUserId, userId)
                .eq(DebtRecord::getCustomerId, customerId)
                .orderByDesc(DebtRecord::getCreateTime)
                .list());
    }

    /**
     * 分页条件查询当前用户的所有欠款记录（带客户名称）
     * 用于欠款列表页面展示
     * 支持筛选：客户多选、单据编号、创建时间范围
     */
    @GetMapping("/debts/all")
    public Result<Map<String, Object>> listAllDebts(
            @RequestParam(defaultValue = "1") Integer pageNum,
            @RequestParam(defaultValue = "10") Integer pageSize,
            @RequestParam(required = false) String customerId,
            @RequestParam(required = false) String orderNo,
            @RequestParam(required = false) String dateStart,
            @RequestParam(required = false) String dateEnd,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "createTime") String sortField,
            @RequestParam(defaultValue = "desc") String sortOrder,
            HttpServletRequest request) {

        Long userId = getCurrentUserId(request);
        LambdaQueryWrapper<DebtRecord> wrapper = buildDebtQuery(userId, customerId, orderNo, dateStart, dateEnd, status, sortOrder);

        Page<DebtRecord> page = new Page<>(pageNum, pageSize);
        debtRecordService.page(page, wrapper);

        // 查询客户信息用于关联
        List<Long> customerIds = page.getRecords().stream()
                .map(DebtRecord::getCustomerId)
                .distinct()
                .toList();

        Map<Long, String> customerNameMap = new HashMap<>();
        if (!customerIds.isEmpty()) {
            customerNameMap.putAll(customerService.lambdaQuery()
                    .in(Customer::getId, customerIds)
                    .list()
                    .stream()
                    .collect(Collectors.toMap(Customer::getId, Customer::getCustomerName, (a, b) -> a)));
        }

        // 组装返回数据
        List<Map<String, Object>> list = page.getRecords().stream().map(debt -> {
            Map<String, Object> map = new HashMap<>();
            map.put("id", debt.getId());
            map.put("customerId", debt.getCustomerId());
            map.put("customerName", customerNameMap.getOrDefault(debt.getCustomerId(), ""));
            map.put("orderId", debt.getOrderId());
            map.put("orderNo", debt.getOrderNo());
            BigDecimal settled = debt.getSettledAmount() != null ? debt.getSettledAmount() : BigDecimal.ZERO;
            map.put("amount", debt.getAmount());
            map.put("settledAmount", settled);
            map.put("unsettledAmount", debt.getAmount().subtract(settled));
            map.put("status", debt.getStatus());
            map.put("remark", debt.getRemark());
            map.put("createTime", debt.getCreateTime());
            return map;
        }).toList();

        Map<String, Object> result = new HashMap<>();
        result.put("list", list);
        result.put("total", page.getTotal());
        result.put("pages", page.getPages());
        result.put("current", page.getCurrent());
        result.put("size", page.getSize());
        return Result.success(result);
    }

    /**
     * 导出欠款列表（Excel）
     * 与 /debts/all 使用完全相同的查询条件，但不分页，导出全部符合条件的数据
     */
    @GetMapping("/debts/export")
    public void exportDebts(
            @RequestParam(required = false) String customerId,
            @RequestParam(required = false) String orderNo,
            @RequestParam(required = false) String dateStart,
            @RequestParam(required = false) String dateEnd,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "createTime") String sortField,
            @RequestParam(defaultValue = "desc") String sortOrder,
            HttpServletRequest request,
            HttpServletResponse response) throws IOException {

        Long userId = getCurrentUserId(request);
        LambdaQueryWrapper<DebtRecord> wrapper = buildDebtQuery(userId, customerId, orderNo, dateStart, dateEnd, status, sortOrder);
        List<DebtRecord> debts = debtRecordService.list(wrapper);

        Map<Long, String> customerNames = buildCustomerNameMap(
                debts.stream().map(DebtRecord::getCustomerId).collect(Collectors.toList()));

        List<Object[]> rows = new ArrayList<>();
        for (DebtRecord debt : debts) {
            BigDecimal settled = debt.getSettledAmount() != null ? debt.getSettledAmount() : BigDecimal.ZERO;
            rows.add(new Object[]{
                    customerNames.getOrDefault(debt.getCustomerId(), ""),
                    debt.getOrderNo(),
                    debt.getAmount(),
                    settled,
                    debt.getAmount().subtract(settled),
                    debtStatusText(debt.getStatus()),
                    debt.getRemark(),
                    debt.getCreateTime() != null
                            ? debt.getCreateTime().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) : ""
            });
        }

        String[] headers = {"客户", "单据编号", "欠款金额", "已结清", "剩余欠款", "状态", "备注", "创建时间"};
        int[] widths = {18, 24, 12, 12, 12, 10, 32, 20};
        String[] aligns = {ExcelUtil.ALIGN_LEFT, ExcelUtil.ALIGN_LEFT,
                ExcelUtil.ALIGN_RIGHT, ExcelUtil.ALIGN_RIGHT, ExcelUtil.ALIGN_RIGHT,
                ExcelUtil.ALIGN_CENTER, ExcelUtil.ALIGN_LEFT, ExcelUtil.ALIGN_CENTER};
        downloadExcel(response, "欠款列表", headers, rows, widths, aligns);
    }

    /**
     * 欠款列表与导出共用的查询条件
     */
    private LambdaQueryWrapper<DebtRecord> buildDebtQuery(Long userId, String customerId, String orderNo,
                                                         String dateStart, String dateEnd, String status,
                                                         String sortOrder) {
        LambdaQueryWrapper<DebtRecord> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(DebtRecord::getUserId, userId);

        if (customerId != null && !customerId.isEmpty()) {
            List<Long> customerIdList = Arrays.stream(customerId.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .map(Long::parseLong)
                    .toList();
            if (!customerIdList.isEmpty()) {
                wrapper.in(DebtRecord::getCustomerId, customerIdList);
            }
        }

        if (orderNo != null && !orderNo.isEmpty()) {
            wrapper.like(DebtRecord::getOrderNo, orderNo);
        }

        if (dateStart != null && !dateStart.isEmpty()) {
            wrapper.ge(DebtRecord::getCreateTime, LocalDate.parse(dateStart).atStartOfDay());
        }
        if (dateEnd != null && !dateEnd.isEmpty()) {
            wrapper.le(DebtRecord::getCreateTime, LocalDate.parse(dateEnd).atTime(23, 59, 59));
        }

        if (status != null && !status.isEmpty()) {
            List<String> statusList = Arrays.stream(status.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
            if (!statusList.isEmpty()) {
                wrapper.in(DebtRecord::getStatus, statusList);
            }
        }

        if ("asc".equalsIgnoreCase(sortOrder)) {
            wrapper.orderByAsc(DebtRecord::getCreateTime);
        } else {
            wrapper.orderByDesc(DebtRecord::getCreateTime);
        }
        return wrapper;
    }

    /** 欠款状态中文 */
    private String debtStatusText(String status) {
        if ("UNSETTLED".equals(status)) return "未结清";
        if ("PARTIAL".equals(status)) return "部分结清";
        if ("SETTLED".equals(status)) return "已结清";
        if ("VOIDED".equals(status)) return "已作废";
        return status != null ? status : "";
    }
}
