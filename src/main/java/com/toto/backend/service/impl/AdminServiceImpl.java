package com.toto.backend.service.impl;

import com.toto.backend.service.MinioService;
import java.time.format.DateTimeParseException;
import com.toto.backend.entity.Employee;
import com.toto.backend.entity.UpdateRequest;
import com.toto.backend.enums.Status;
import com.toto.backend.exception.AppException;
import com.toto.backend.exception.ErrorCode;
import com.toto.backend.repository.EmployeeRepository;
import com.toto.backend.repository.UpdateRequestRepository;
import com.toto.backend.service.AdminService;
import com.toto.backend.service.EmailService;
import com.toto.backend.service.ExportService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
@Slf4j
public class AdminServiceImpl implements AdminService {

    private static final DateTimeFormatter DATETIME_FMT = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm");
    private static final List<String> EXPORT_HEADERS = List.of(
            "Mã NV", "Họ tên", "Trường thay đổi", "Giá trị cũ", "Giá trị mới",
            "Trạng thái", "Ghi chú admin", "Thời gian gửi", "Thời gian duyệt");

    private final UpdateRequestRepository updateRequestRepository;
    private final EmployeeRepository employeeRepository;
    private final EmailService emailService;
    private final ExportService exportService;
    private final MinioService minioService;

    @Override
    public List<UpdateRequest> getRequests(String statusFilter) {
        List<UpdateRequest> requests = findRequests(statusFilter);
        // Stored links expire, so sign a fresh one on every read (not persisted: no transaction here)
        requests.forEach(r -> r.setFileUrl(minioService.refreshUrl(r.getFileUrl())));
        return requests;
    }

    private List<UpdateRequest> findRequests(String statusFilter) {
        if (statusFilter == null || statusFilter.isBlank() || "ALL".equalsIgnoreCase(statusFilter)) {
            return updateRequestRepository.findAllByOrderByCreatedAtDesc();
        }
        try {
            Status status = Status.valueOf(statusFilter.toUpperCase());
            return updateRequestRepository.findByStatusOrderByCreatedAtDesc(status);
        } catch (IllegalArgumentException e) {
            return updateRequestRepository.findAllByOrderByCreatedAtDesc();
        }
    }

    @Override
    @Transactional
    public void approveRequest(Long requestId, String adminId) {
        approveOne(requestId, adminId);
    }

    @Override
    @Transactional
    public void rejectRequest(Long requestId, String adminId, String adminNote) {
        rejectOne(requestId, adminId, adminNote);
    }

    @Override
    @Transactional
    public void approveRequestsBulk(List<Long> requestIds, String adminId) {
        for (Long requestId : requestIds) {
            try {
                approveOne(requestId, adminId);
            } catch (AppException e) {
                log.warn("[ADMIN BULK APPROVE] Skip request {}: {}", requestId, e.getMessage());
            }
        }
    }

    @Override
    @Transactional
    public void rejectRequestsBulk(List<Long> requestIds, String adminId, String adminNote) {
        for (Long requestId : requestIds) {
            try {
                rejectOne(requestId, adminId, adminNote);
            } catch (AppException e) {
                log.warn("[ADMIN BULK REJECT] Skip request {}: {}", requestId, e.getMessage());
            }
        }
    }

    @Override
    public byte[] exportRequestsToExcel(String statusFilter) {
        return exportService.toExcel(EXPORT_HEADERS, buildExportRows(statusFilter), "Update Requests");
    }

    @Override
    public byte[] exportRequestsToPdf(String statusFilter) {
        return exportService.toPdf(EXPORT_HEADERS, buildExportRows(statusFilter), "Danh sách yêu cầu cập nhật");
    }

    private List<Map<String, String>> buildExportRows(String statusFilter) {
        List<Map<String, String>> rows = new ArrayList<>();
        for (UpdateRequest req : findRequests(statusFilter)) {
            Map<String, String> row = new LinkedHashMap<>();
            row.put("Mã NV", nullToEmpty(req.getEmployeeId()));
            row.put("Họ tên", nullToEmpty(req.getEmployeeName()));
            row.put("Trường thay đổi", nullToEmpty(req.getFieldLabel()));
            row.put("Giá trị cũ", nullToEmpty(req.getOldValue()));
            row.put("Giá trị mới", nullToEmpty(req.getNewValue()));
            row.put("Trạng thái", req.getStatus() != null ? req.getStatus().name() : "");
            row.put("Ghi chú admin", nullToEmpty(req.getAdminNote()));
            row.put("Thời gian gửi", req.getCreatedAt() != null ? req.getCreatedAt().format(DATETIME_FMT) : "");
            row.put("Thời gian duyệt", req.getReviewedAt() != null ? req.getReviewedAt().format(DATETIME_FMT) : "");
            rows.add(row);
        }
        return rows;
    }

    private String nullToEmpty(String value) {
        return value != null ? value : "";
    }

    private void approveOne(Long requestId, String adminId) {
        UpdateRequest req = updateRequestRepository.findById(requestId)
                .orElseThrow(() -> new AppException(ErrorCode.DATA_NOT_FOUND));

        if (req.getStatus() != Status.PENDING) {
            throw new AppException(ErrorCode.INVALID_REQUEST);
        }

        Employee emp = employeeRepository.findByEmployeeId(req.getEmployeeId())
                .orElseThrow(() -> new AppException(ErrorCode.USER_NOT_FOUND));

        applyFieldChange(emp, req.getFieldLabel(), req.getNewValue());
        employeeRepository.save(emp);

        req.setStatus(Status.APPROVED);
        req.setReviewedAt(LocalDateTime.now());
        updateRequestRepository.save(req);

        emailService.sendUpdateRequestApprovedEmail(
                emp.getEmail(), emp.getFullName(), req.getFieldLabel(), req.getNewValue());

        log.info("[ADMIN APPROVE] {} approved request {} for employee {}", adminId, requestId, req.getEmployeeId());
    }

    private void rejectOne(Long requestId, String adminId, String adminNote) {
        UpdateRequest req = updateRequestRepository.findById(requestId)
                .orElseThrow(() -> new AppException(ErrorCode.DATA_NOT_FOUND));

        if (req.getStatus() != Status.PENDING) {
            throw new AppException(ErrorCode.INVALID_REQUEST);
        }

        req.setStatus(Status.REJECTED);
        req.setAdminNote(adminNote != null ? adminNote.trim() : "");
        req.setReviewedAt(LocalDateTime.now());
        updateRequestRepository.save(req);

        log.info("[ADMIN REJECT] {} rejected request {} for employee {}", adminId, requestId, req.getEmployeeId());
    }

    private void applyFieldChange(Employee emp, String fieldLabel, String newValue) {
        if (newValue == null) return;
        switch (fieldLabel) {
            case "Email" -> emp.setEmail(newValue);
            case "Email cá nhân" -> emp.setPersonalEmail(newValue);
            case "Số điện thoại" -> emp.setPhone(newValue);
            case "CCCD" -> emp.setIdCard(newValue);
            case "Ngày sinh" -> emp.setBirthDate(parseDate(newValue));
            case "Ngày vào làm" -> emp.setStartDate(parseDate(newValue));
            case "Giới tính" -> emp.setGender(newValue);
            case "Dân tộc" -> emp.setEthnicity(newValue);
            case "Tỉnh/TP thường trú" -> emp.setProvince(newValue);
            case "Phường/Xã thường trú" -> emp.setDistrict(newValue);
            case "Tỉnh/TP tạm trú" -> emp.setTempProvince(newValue);
            case "Phường/Xã tạm trú" -> emp.setTempDistrict(newValue);
            case "Mã số thuế" -> emp.setTaxCode(newValue);
            case "Số tài khoản ngân hàng" -> emp.setBankAccount(newValue);
            case "Tên ngân hàng" -> emp.setBankName(newValue);
            case "Mã BHXH" -> emp.setInsuranceCode(newValue);
            // Never mark a request approved when nothing can be applied
            default -> throw new AppException(ErrorCode.INVALID_REQUEST);
        }
    }

    private LocalDate parseDate(String value) {
        try {
            return LocalDate.parse(value);
        } catch (DateTimeParseException e) {
            throw new AppException(ErrorCode.INVALID_REQUEST);
        }
    }
}
