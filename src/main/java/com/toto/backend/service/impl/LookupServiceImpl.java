package com.toto.backend.service.impl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toto.backend.dto.object.CategoryPeriodDTO;
import com.toto.backend.dto.object.FeedbackStatus;
import com.toto.backend.entity.LookupCategory;
import com.toto.backend.entity.LookupFeedback;
import com.toto.backend.exception.AppException;
import com.toto.backend.exception.ErrorCode;
import com.toto.backend.repository.LookupCategoryRepository;
import com.toto.backend.repository.LookupFeedbackRepository;
import com.toto.backend.service.ExcelParserService;
import com.toto.backend.service.ExportService;
import com.toto.backend.service.LookupService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class LookupServiceImpl implements LookupService {

    private final LookupCategoryRepository categoryRepository;
    private final LookupFeedbackRepository feedbackRepository;
    private final ExcelParserService excelParserService;
    private final ExportService exportService;

    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("dd/MM/yyyy");

    @Override
    public Map<String, List<CategoryPeriodDTO>> getCategories() {
        List<LookupCategory> categories = categoryRepository.findByStatusOrderByCategoryNameAsc(1);
        Map<String, List<CategoryPeriodDTO>> result = new LinkedHashMap<>();

        for (LookupCategory cat : categories) {
            String period = cat.getPeriod() != null
                    ? cat.getPeriod().format(DATE_FMT)
                    : "Mặc định";

            String name = (cat.getCategoryName() == null || cat.getCategoryName().isBlank())
                    ? "Khác"
                    : cat.getCategoryName();

            result.computeIfAbsent(name, k -> new ArrayList<>())
                    .add(CategoryPeriodDTO.builder()
                            .categoryId(cat.getId())
                            .categoryName(cat.getCategoryName())
                            .period(period)
                            .feedbackType(cat.getFeedbackType())
                            .customOptions(cat.getCustomOptions())
                            .isPriority(Boolean.TRUE.equals(cat.getIsPriority()))
                            .build());
        }

        result.forEach((k, v) ->
                v.sort(Comparator.comparingLong(CategoryPeriodDTO::getCategoryId).reversed())
        );

        return result;
    }

    @Override
    public FeedbackStatus getFeedback(String employeeId, Long categoryId) {
        return feedbackRepository.findByEmployeeIdAndCategoryId(employeeId, categoryId)
                .map(f -> FeedbackStatus.builder()
                        .status(f.getStatusValue())
                        .note(f.getNote())
                        .build())
                .orElse(FeedbackStatus.builder().status("").note("").build());
    }

    @Override
    @Transactional
    public LookupCategory createCategory(String categoryName, String fileLink,
                                         LocalDate period, String feedbackType,
                                         String customOptions, boolean isPriority,
                                         MultipartFile file) {
        String dataJson = null;
        if (file != null && !file.isEmpty()) {
            dataJson = excelParserService.parseToJson(file);
        }

        LookupCategory cat = LookupCategory.builder()
                .categoryName(categoryName.trim())
                .fileLink(fileLink)
                .period(period)
                .feedbackType(feedbackType != null ? feedbackType.toUpperCase() : "NONE")
                .customOptions(customOptions)
                .isPriority(isPriority)
                .dataJson(dataJson)
                .status(1)
                .build();
        return categoryRepository.save(cat);
    }

    @Override
    public Map<String, Object> getCategoryData(Long categoryId, String employeeId) {
        LookupCategory cat = categoryRepository.findById(categoryId)
                .orElseThrow(() -> new AppException(ErrorCode.DATA_NOT_FOUND));

        if (cat.getDataJson() == null || cat.getDataJson().isBlank()) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("headers", List.of());
            empty.put("rows", List.of());
            return empty;
        }

        try {
            ObjectMapper mapper = new ObjectMapper();
            Map<String, Object> data = mapper.readValue(cat.getDataJson(), new TypeReference<>() {});

            if (employeeId != null) {
                @SuppressWarnings("unchecked")
                List<Map<String, String>> rows = (List<Map<String, String>>) data.get("rows");
                if (rows != null) {
                    // Match on the employee id column when the sheet has a recognisable one,
                    // so an id mentioned elsewhere (e.g. as a manager) does not expose the row
                    List<String> idColumns = ((List<?>) data.get("headers")).stream()
                            .map(String::valueOf)
                            .filter(h -> h.trim().toLowerCase().matches("(mã\\s*(số\\s*)?(nhân viên|nv)|msnv|employee\\s*(id|code))"))
                            .toList();
                    List<Map<String, String>> filtered = rows.stream()
                            .filter(row -> (idColumns.isEmpty() ? row.values().stream() : idColumns.stream().map(row::get))
                                    .anyMatch(v -> v != null && v.trim().equalsIgnoreCase(employeeId)))
                            .collect(Collectors.toList());

                    if (filtered.size() >= 2) {
                        // Nhân viên có từ 2 dòng dữ liệu trở lên: chia lại thành 3 cột
                        // (cột 1 là tiêu đề, cột 2 là giá trị 1, cột 3 là giá trị 2, ...)
                        @SuppressWarnings("unchecked")
                        List<String> originalHeaders = (List<String>) data.get("headers");

                        List<String> newHeaders = new ArrayList<>();
                        newHeaders.add("Tiêu đề");
                        for (int i = 1; i <= filtered.size(); i++) {
                            newHeaders.add("Giá trị " + i);
                        }

                        List<Map<String, String>> reshaped = new ArrayList<>();
                        for (String header : originalHeaders) {
                            Map<String, String> newRow = new LinkedHashMap<>();
                            newRow.put("Tiêu đề", header);
                            for (int i = 0; i < filtered.size(); i++) {
                                newRow.put("Giá trị " + (i + 1), filtered.get(i).getOrDefault(header, ""));
                            }
                            reshaped.add(newRow);
                        }

                        data.put("headers", newHeaders);
                        data.put("rows", reshaped);
                    } else {
                        data.put("rows", filtered);
                    }
                }
            }

            return data;
        } catch (Exception e) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("headers", List.of());
            err.put("rows", List.of());
            return err;
        }
    }

    @Override
    public byte[] exportCategoryDataToExcel(Long categoryId, String employeeId) {
        return exportService.toExcel(extractHeaders(categoryId, employeeId), extractRows(categoryId, employeeId), "Lookup");
    }

    @Override
    public byte[] exportCategoryDataToPdf(Long categoryId, String employeeId) {
        LookupCategory cat = categoryRepository.findById(categoryId)
                .orElseThrow(() -> new AppException(ErrorCode.DATA_NOT_FOUND));
        String title = (cat.getCategoryName() == null ? "" : cat.getCategoryName())
                + (cat.getPeriod() != null ? " - " + cat.getPeriod().format(DATE_FMT) : "");
        return exportService.toPdf(extractHeaders(categoryId, employeeId), extractRows(categoryId, employeeId), title);
    }

    @SuppressWarnings("unchecked")
    private List<String> extractHeaders(Long categoryId, String employeeId) {
        Map<String, Object> data = getCategoryData(categoryId, employeeId);
        return (List<String>) data.getOrDefault("headers", List.of());
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, String>> extractRows(Long categoryId, String employeeId) {
        Map<String, Object> data = getCategoryData(categoryId, employeeId);
        return (List<Map<String, String>>) data.getOrDefault("rows", List.of());
    }

    @Override
    @Transactional
    public void submitFeedback(String employeeId, Long categoryId, String status, String note) {
        LookupCategory category = categoryRepository.findById(categoryId)
                .orElseThrow(() -> new AppException(ErrorCode.DATA_NOT_FOUND));

        LookupFeedback feedback = feedbackRepository
                .findByEmployeeIdAndCategoryId(employeeId, categoryId)
                .orElse(LookupFeedback.builder()
                        .employeeId(employeeId)
                        .category(category)
                        .build());

        feedback.setStatusValue(status);
        feedback.setNote(note);
        feedback.setUpdatedAt(LocalDateTime.now());
        feedbackRepository.save(feedback);
    }
}
