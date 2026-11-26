package ai.datatalk.app;

import static org.assertj.core.api.Assertions.assertThat;

import ai.datatalk.shared.QueryResult;
import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

class ReportRendererTest {
    private final ReportRenderer renderer = new ReportRenderer();
    private final QueryResult results = new QueryResult(List.of("label", "revenue"),
        List.of(Map.of("label", " =2+2", "revenue", new BigDecimal("-12.5"))), "SELECT", 4, false);

    @Test
    void csvQuotesTextAndPreservesActualNumericValues() {
        String csv = new String(renderer.render(ReportsController.Format.CSV, "Sales", "Demo", results), StandardCharsets.UTF_8);
        assertThat(csv).isEqualTo("\"label\",\"revenue\"\r\n\"' =2+2\",\"-12.5\"\r\n");
        assertThat(ReportRenderer.spreadsheetText("ordinary text")).isEqualTo("ordinary text");
    }

    @Test
    void excelStoresLabelsAsTextAndNumbersAsNumbers() throws Exception {
        byte[] bytes = renderer.render(ReportsController.Format.EXCEL, "Sales", "Demo", results);
        try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            var row = workbook.getSheet("Data").getRow(1);
            assertThat(row.getCell(0).getCellType()).isEqualTo(CellType.STRING);
            assertThat(row.getCell(1).getNumericCellValue()).isEqualTo(-12.5);
        }
    }

    @Test
    void pdfRendersAnActualDocument() {
        byte[] bytes = renderer.render(ReportsController.Format.PDF, "Sales & expenses", "Demo", results);
        assertThat(new String(bytes, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
    }
}
