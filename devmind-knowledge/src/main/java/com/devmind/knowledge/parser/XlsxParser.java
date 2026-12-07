package com.devmind.knowledge.parser;

import com.devmind.knowledge.config.KnowledgeProperties;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;

/** XLSX：按工作表保留表头/行/单元格文本；shN 工作表定位，单元格值以 DataFormatter 呈现。 */
@Component
public class XlsxParser implements KnowledgeParser {

    @Override
    public String format() {
        return "XLSX";
    }

    @Override
    public ParsedDocument parse(byte[] bytes, KnowledgeProperties props) {
        try (Workbook workbook = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            DataFormatter formatter = new DataFormatter();
            StringBuilder body = new StringBuilder();
            List<Section> sections = new ArrayList<>();
            int sheets = Math.min(workbook.getNumberOfSheets(), props.getMaxSheets());
            int cells = 0;
            boolean cellLimit = false;
            for (int i = 0; i < sheets && !cellLimit; i++) {
                Sheet sheet = workbook.getSheetAt(i);
                String label = "工作表 " + sheet.getSheetName();
                if (!body.isEmpty()) {
                    body.append("\n\n");
                }
                int start = body.length();
                body.append("【").append(label).append("】\n");
                for (Row row : sheet) {
                    List<String> values = new ArrayList<>();
                    for (Cell cell : row) {
                        if (++cells > props.getMaxCells()) {
                            cellLimit = true;
                            break;
                        }
                        values.add(formatter.formatCellValue(cell).replace('\n', ' '));
                    }
                    if (!values.isEmpty()) {
                        body.append(String.join("\t", values)).append('\n');
                    }
                    if (cellLimit) {
                        break;
                    }
                }
                sections.add(new Section("sh" + (i + 1), label, "SHEET", start, body.length()));
            }
            String status = cellLimit || workbook.getNumberOfSheets() > sheets ? "PARTIAL" : "SUCCEEDED";
            String error = null;
            if (workbook.getNumberOfSheets() > sheets) {
                error = "工作簿共 " + workbook.getNumberOfSheets() + " 个工作表，超过上限 " + sheets;
            } else if (cellLimit) {
                error = "单元格数超过上限 " + props.getMaxCells() + "，仅解析前部内容";
            }
            return new ParsedDocument(body.toString(), sections, status, error);
        } catch (Exception e) {
            return ParsedDocument.failed("XLSX 解析失败: " + e.getMessage());
        }
    }
}
