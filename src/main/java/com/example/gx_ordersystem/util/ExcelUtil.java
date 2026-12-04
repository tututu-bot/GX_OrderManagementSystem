package com.example.gx_ordersystem.util;

import org.apache.poi.ss.usermodel.BorderStyle;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.VerticalAlignment;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Excel 导出工具
 * 作用: 把表头 + 数据行写成一个 .xlsx 文件（单工作表），供 Controller 直接写回浏览器下载
 *
 * 格式约定:
 * - 表头加粗、居中、浅灰底纹；所有单元格细边框、垂直居中
 * - 数字单元格右对齐并按金额格式显示，文本按列对齐方式（左/中/右）
 * - 支持多行表头与纵向合并（一个订单占多行时，订单级字段合并成一格）
 */
public class ExcelUtil {

    public static final String ALIGN_LEFT = "left";
    public static final String ALIGN_CENTER = "center";
    public static final String ALIGN_RIGHT = "right";

    private ExcelUtil() {
    }

    /**
     * 生成 xlsx（单行表头、不合并、默认列宽）
     */
    public static byte[] build(String sheetName, String[] headers, List<Object[]> rows) {
        List<Object[]> headerRows = new ArrayList<>();
        headerRows.add(headers);
        return build(sheetName, headerRows, rows, List.of(), null, null);
    }

    /**
     * 生成 xlsx（多行表头 + 合并 + 默认列宽）
     */
    public static byte[] build(String sheetName, List<Object[]> headerRows, List<Object[]> rows, List<int[]> merges) {
        return build(sheetName, headerRows, rows, merges, null, null);
    }

    /**
     * 生成 xlsx 文件内容
     *
     * @param sheetName    工作表名称
     * @param headerRows   表头（可多行，加粗居中带底纹）
     * @param rows         数据行
     * @param merges       合并区域，每个元素为 {起始行, 结束行, 起始列, 结束列}，行列均从 0 开始
     * @param columnWidths 每列宽度（单位: 字符数），null 或不足时用默认值
     * @param columnAligns 每列对齐方式（left/center/right），null 或不足时按文本左对齐
     * @return xlsx 文件字节内容
     */
    public static byte[] build(String sheetName, List<Object[]> headerRows, List<Object[]> rows,
                               List<int[]> merges, int[] columnWidths, String[] columnAligns) {
        try (XSSFWorkbook workbook = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {

            Sheet sheet = workbook.createSheet(sheetName);

            CellStyle headerStyle = createHeaderStyle(workbook);
            CellStyle leftStyle = createDataStyle(workbook, HorizontalAlignment.LEFT, false);
            CellStyle centerStyle = createDataStyle(workbook, HorizontalAlignment.CENTER, false);
            CellStyle rightStyle = createDataStyle(workbook, HorizontalAlignment.RIGHT, true);

            int rowIndex = 0;
            for (Object[] headerValues : headerRows) {
                Row headerRow = sheet.createRow(rowIndex);
                headerRow.setHeightInPoints(22);
                rowIndex++;
                for (int i = 0; i < headerValues.length; i++) {
                    if (headerValues[i] == null) {
                        continue;
                    }
                    Cell cell = headerRow.createCell(i);
                    cell.setCellValue(String.valueOf(headerValues[i]));
                    cell.setCellStyle(headerStyle);
                }
            }
            sheet.createFreezePane(0, rowIndex);

            for (Object[] values : rows) {
                Row row = sheet.createRow(rowIndex);
                row.setHeightInPoints(20);
                rowIndex++;
                for (int i = 0; i < values.length; i++) {
                    Object value = values[i];
                    Cell cell = row.createCell(i);
                    if (value == null) {
                        cell.setBlank();
                        cell.setCellStyle(styleFor(alignmentOf(columnAligns, i), false,
                                leftStyle, centerStyle, rightStyle));
                        continue;
                    }
                    if (value instanceof Number number) {
                        cell.setCellValue(number.doubleValue());
                        cell.setCellStyle(rightStyle);
                    } else {
                        cell.setCellValue(String.valueOf(value));
                        cell.setCellStyle(styleFor(alignmentOf(columnAligns, i), false,
                                leftStyle, centerStyle, rightStyle));
                    }
                }
            }

            for (int[] merge : merges) {
                if (merge[1] > merge[0] || merge[3] > merge[2]) {
                    sheet.addMergedRegion(new CellRangeAddress(merge[0], merge[1], merge[2], merge[3]));
                }
            }

            int columnCount = 0;
            for (Object[] headerValues : headerRows) {
                columnCount = Math.max(columnCount, headerValues.length);
            }
            for (int i = 0; i < columnCount; i++) {
                int width = columnWidths != null && i < columnWidths.length ? columnWidths[i] : 18;
                sheet.setColumnWidth(i, width * 256);
            }

            workbook.write(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("生成 Excel 失败", e);
        }
    }

    private static String alignmentOf(String[] columnAligns, int column) {
        if (columnAligns != null && column < columnAligns.length && columnAligns[column] != null) {
            return columnAligns[column];
        }
        return ALIGN_LEFT;
    }

    private static CellStyle styleFor(String alignment, boolean numeric,
                                      CellStyle leftStyle, CellStyle centerStyle, CellStyle rightStyle) {
        if (numeric || ALIGN_RIGHT.equals(alignment)) {
            return rightStyle;
        }
        if (ALIGN_CENTER.equals(alignment)) {
            return centerStyle;
        }
        return leftStyle;
    }

    private static CellStyle createHeaderStyle(XSSFWorkbook workbook) {
        CellStyle style = workbook.createCellStyle();
        Font font = workbook.createFont();
        font.setBold(true);
        style.setFont(font);
        style.setAlignment(HorizontalAlignment.CENTER);
        style.setVerticalAlignment(VerticalAlignment.CENTER);
        style.setFillForegroundColor(IndexedColors.GREY_25_PERCENT.getIndex());
        style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        applyThinBorder(style, IndexedColors.GREY_40_PERCENT);
        return style;
    }

    private static CellStyle createDataStyle(XSSFWorkbook workbook, HorizontalAlignment alignment, boolean money) {
        CellStyle style = workbook.createCellStyle();
        style.setAlignment(alignment);
        style.setVerticalAlignment(VerticalAlignment.CENTER);
        if (money) {
            style.setDataFormat(workbook.createDataFormat().getFormat("#,##0.00"));
        }
        applyThinBorder(style, IndexedColors.GREY_25_PERCENT);
        return style;
    }

    private static void applyThinBorder(CellStyle style, IndexedColors color) {
        style.setBorderTop(BorderStyle.THIN);
        style.setBorderBottom(BorderStyle.THIN);
        style.setBorderLeft(BorderStyle.THIN);
        style.setBorderRight(BorderStyle.THIN);
        style.setTopBorderColor(color.getIndex());
        style.setBottomBorderColor(color.getIndex());
        style.setLeftBorderColor(color.getIndex());
        style.setRightBorderColor(color.getIndex());
    }
}
