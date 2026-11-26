package ai.datatalk.app;

import ai.datatalk.shared.QueryResult;
import com.openhtmltopdf.outputdevice.helper.ExternalResourceControlPriority;
import com.openhtmltopdf.pdfboxout.PdfRendererBuilder;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
class ReportRenderer {
    private static final int MAX_CELLS = 25_000;
    private static final int MAX_CHARACTERS = 2_000_000;
    private static final int MAX_PDF_COLUMNS = 12;
    private final Semaphore slots = new Semaphore(2);

    byte[] render(ReportsController.Format format, String title, String source, QueryResult result) {
        validateSize(format, result);
        if (!slots.tryAcquire()) {
            throw ApiException.unavailable("EXPORT_BUSY", "Report generation is busy. Try again shortly.");
        }
        try {
            return switch (format) {
                case CSV -> csv(result);
                case EXCEL -> excel(title, source, result);
                case PDF -> pdf(title, source, result);
            };
        } catch (IOException | UncheckedIOException error) {
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "EXPORT_FAILED", "The report could not be generated.");
        } finally {
            slots.release();
        }
    }

    private static void validateSize(ReportsController.Format format, QueryResult result) {
        int columnCount = result.columns().size();
        if ((long) columnCount * result.rows().size() > MAX_CELLS || columnCount > 128
            || (format == ReportsController.Format.PDF && columnCount > MAX_PDF_COLUMNS)) {
            throw tooLarge();
        }
        long textSize = result.rows().stream().flatMap(row -> row.values().stream()).map(ReportRenderer::text)
            .mapToLong(String::length).sum();
        if (textSize > MAX_CHARACTERS) {
            throw tooLarge();
        }
    }

    private static ApiException tooLarge() {
        return ApiException.badRequest("EXPORT_TOO_LARGE", "Reduce the number of rows or columns and try exporting again.");
    }

    private static byte[] csv(QueryResult result) {
        StringBuilder content = new StringBuilder();
        appendCsvRow(content, result.columns().stream().map(name -> (Object) name).toList());
        for (Map<String, Object> row : result.rows()) {
            appendCsvRow(content, result.columns().stream().map(row::get).toList());
        }
        return content.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void appendCsvRow(StringBuilder content, List<Object> row) {
        for (int i = 0; i < row.size(); i++) {
            if (i > 0) {
                content.append(',');
            }
            Object value = row.get(i);
            String text = value instanceof Number ? text(value) : spreadsheetText(text(value));
            content.append('"').append(text.replace("\"", "\"\"")).append('"');
        }
        content.append("\r\n");
    }

    static String spreadsheetText(String text) {
        for (int i = 0; i < text.length(); i++) {
            char character = text.charAt(i);
            if ("=+-@\t\r\n".indexOf(character) >= 0) {
                return "'" + text;
            }
            if (!Character.isWhitespace(character) && !Character.isISOControl(character)
                && Character.getType(character) != Character.FORMAT && !Character.isSpaceChar(character)) {
                return text;
            }
        }
        return text;
    }

    private static byte[] excel(String title, String source, QueryResult result) throws IOException {
        try (var workbook = new XSSFWorkbook(); var output = new ByteArrayOutputStream()) {
            var meta = workbook.createSheet("Report");
            List<String> info = List.of(title, source, Instant.now().toString(), details(result));
            for (int i = 0; i < info.size(); i++) {
                meta.createRow(i).createCell(0).setCellValue(spreadsheetText(info.get(i)));
            }
            meta.setColumnWidth(0, 70 * 256);

            var data = workbook.createSheet("Data");
            var font = workbook.createFont();
            font.setBold(true);
            var headerStyle = workbook.createCellStyle();
            headerStyle.setFont(font);
            var header = data.createRow(0);
            for (int column = 0; column < result.columns().size(); column++) {
                Cell cell = header.createCell(column);
                cell.setCellStyle(headerStyle);
                cell.setCellValue(spreadsheetText(result.columns().get(column)));
                data.setColumnWidth(column, 20 * 256);
            }
            data.createFreezePane(0, 1);
            for (int i = 0; i < result.rows().size(); i++) {
                var row = data.createRow(i + 1);
                for (int column = 0; column < result.columns().size(); column++) {
                    setSpreadsheetCell(row.createCell(column), result.rows().get(i).get(result.columns().get(column)));
                }
            }
            workbook.write(output);
            return output.toByteArray();
        }
    }

    private static void setSpreadsheetCell(Cell cell, Object value) {
        if (value instanceof Boolean bool) {
            cell.setCellValue(bool);
            return;
        }
        if (value instanceof Number number) {
            double asDouble = number.doubleValue();
            if (Double.isFinite(asDouble) && new BigDecimal(number.toString()).stripTrailingZeros().precision() <= 15) {
                cell.setCellValue(asDouble);
                return;
            }
        }
        String text = text(value);
        if (text.length() > 32_767) {
            throw tooLarge();
        }
        cell.setCellValue(value instanceof Number ? text : spreadsheetText(text));
    }

    private static byte[] pdf(String title, String source, QueryResult result) throws IOException {
        StringBuilder html = new StringBuilder("""
            <html xmlns="http://www.w3.org/1999/xhtml"><head><style>
            @page { size: A4 landscape; margin: 18mm }
            body { font-family: sans-serif; color: #182333; font-size: 10pt }
            h1 { font-size: 22pt; margin: 0 }
            p { color: #465266; margin: 5px 0 12px }
            table { width: 100%; border-collapse: collapse; table-layout: fixed; -fs-table-paginate: paginate }
            th,td { border: 1px solid #ccd1da; padding: 5px; text-align: left; word-wrap: break-word }
            th { background-color: #e9edf3; }
            </style></head><body>
            """);
        html.append("<h1>").append(xml(title)).append("</h1><p>")
            .append(xml(source)).append(" · ").append(xml(Instant.now().toString())).append("</p><p>")
            .append(xml(details(result))).append("</p><table><thead><tr>");
        for (String column : result.columns()) {
            html.append("<th>").append(xml(column)).append("</th>");
        }
        html.append("</tr></thead><tbody>");
        for (Map<String, Object> row : result.rows()) {
            html.append("<tr>");
            for (String column : result.columns()) {
                html.append("<td>").append(xml(text(row.get(column)))).append("</td>");
            }
            html.append("</tr>");
        }
        html.append("</tbody></table></body></html>");
        try (var output = new ByteArrayOutputStream()) {
            var builder = new PdfRendererBuilder();
            builder.useExternalResourceAccessControl((uri, type) -> false, ExternalResourceControlPriority.RUN_BEFORE_RESOLVING_URI);
            builder.withHtmlContent(html.toString(), null);
            builder.toStream(output);
            builder.run();
            return output.toByteArray();
        }
    }

    private static String details(QueryResult result) {
        return result.rows().size() + " rows · " + result.durationMs() + " ms"
            + (result.truncated() ? " · Results reached the configured limit" : "");
    }

    private static String text(Object value) {
        return value == null ? "" : value.toString();
    }

    private static String xml(String value) {
        StringBuilder text = new StringBuilder(value.length());
        value.codePoints().filter(code -> code == 9 || code == 10 || code == 13
            || (code >= 32 && code <= 0xD7FF) || (code >= 0xE000 && code <= 0xFFFD) || code >= 0x10000)
            .forEach(text::appendCodePoint);
        return text.toString().replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
