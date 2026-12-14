package com.toto.backend.service.impl;

import com.lowagie.text.Document;
import com.lowagie.text.Element;
import com.lowagie.text.Font;
import com.lowagie.text.PageSize;
import com.lowagie.text.Paragraph;
import com.lowagie.text.pdf.PdfPCell;
import com.lowagie.text.pdf.PdfPTable;
import com.lowagie.text.pdf.PdfWriter;
import com.toto.backend.exception.AppException;
import com.toto.backend.exception.ErrorCode;
import com.toto.backend.service.ExportService;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Service;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Map;

@Service
@Slf4j
public class ExportServiceImpl implements ExportService {

    @Override
    public byte[] toExcel(List<String> headers, List<Map<String, String>> rows, String sheetName) {
        try (XSSFWorkbook workbook = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = workbook.createSheet(sheetName == null || sheetName.isBlank() ? "Data" : sheetName);

            Row headerRow = sheet.createRow(0);
            for (int col = 0; col < headers.size(); col++) {
                headerRow.createCell(col).setCellValue(headers.get(col));
            }

            for (int r = 0; r < rows.size(); r++) {
                Row row = sheet.createRow(r + 1);
                Map<String, String> data = rows.get(r);
                for (int col = 0; col < headers.size(); col++) {
                    row.createCell(col).setCellValue(data.getOrDefault(headers.get(col), ""));
                }
            }

            for (int col = 0; col < headers.size(); col++) {
                sheet.autoSizeColumn(col);
            }

            workbook.write(out);
            return out.toByteArray();
        } catch (Exception e) {
            log.error("[EXPORT] Excel export failed: {}", e.getMessage());
            throw new AppException(ErrorCode.INVALID_REQUEST);
        }
    }

    @Override
    public byte[] toPdf(List<String> headers, List<Map<String, String>> rows, String title) {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Document document = new Document(PageSize.A4.rotate(), 20, 20, 30, 20);
            PdfWriter.getInstance(document, out);
            document.open();

            Font titleFont = new Font(Font.HELVETICA, 14, Font.BOLD);
            Font headerFont = new Font(Font.HELVETICA, 9, Font.BOLD, Color.WHITE);
            Font cellFont = new Font(Font.HELVETICA, 8);

            if (title != null && !title.isBlank()) {
                Paragraph p = new Paragraph(title, titleFont);
                p.setAlignment(Element.ALIGN_CENTER);
                p.setSpacingAfter(12);
                document.add(p);
            }

            PdfPTable table = new PdfPTable(Math.max(headers.size(), 1));
            table.setWidthPercentage(100);

            for (String header : headers) {
                PdfPCell cell = new PdfPCell(new Paragraph(header, headerFont));
                cell.setBackgroundColor(new Color(0x23, 0x46, 0x99));
                cell.setPadding(5);
                table.addCell(cell);
            }

            for (Map<String, String> row : rows) {
                for (String header : headers) {
                    PdfPCell cell = new PdfPCell(new Paragraph(row.getOrDefault(header, ""), cellFont));
                    cell.setPadding(4);
                    table.addCell(cell);
                }
            }

            document.add(table);
            document.close();
            return out.toByteArray();
        } catch (Exception e) {
            log.error("[EXPORT] PDF export failed: {}", e.getMessage());
            throw new AppException(ErrorCode.INVALID_REQUEST);
        }
    }
}
