package com.toto.backend.service;

import java.util.List;
import java.util.Map;

public interface ExportService {
    byte[] toExcel(List<String> headers, List<Map<String, String>> rows, String sheetName);
    byte[] toPdf(List<String> headers, List<Map<String, String>> rows, String title);
}
