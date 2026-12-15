package com.toto.backend.service.impl;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import com.toto.backend.dto.request.UpdateRequestDto;
import com.toto.backend.dto.response.EmployeeProfileResponse;
import com.toto.backend.entity.*;
import com.toto.backend.enums.Status;
import com.toto.backend.exception.AppException;
import com.toto.backend.exception.ErrorCode;
import com.toto.backend.repository.*;
import com.toto.backend.service.EmployeeService;
import com.toto.backend.service.MinioService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.format.DateTimeFormatter;
import java.util.*;

@Service
@RequiredArgsConstructor
@Slf4j
public class EmployeeServiceImpl implements EmployeeService {

    private final EmployeeRepository employeeRepository;
    private final UpdateRequestRepository updateRequestRepository;
    private final FieldConfigRepository fieldConfigRepository;
    private final ConfirmationRepository confirmationRepository;
    private final SystemConfigRepository systemConfigRepository;
    private final MinioService minioService;

    private static final DateTimeFormatter DATE_DISPLAY = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final DateTimeFormatter DATE_FORM = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    @Override
    public EmployeeProfileResponse getProfile(String employeeId) {
        Employee emp = employeeRepository.findByEmployeeId(employeeId)
                .orElseThrow(() -> new AppException(ErrorCode.USER_NOT_FOUND));

        List<UpdateRequest> pendingRequests = updateRequestRepository
                .findByEmployeeIdAndStatusOrderByCreatedAtDesc(employeeId, Status.PENDING);

        Map<String, String> pendingMap = new LinkedHashMap<>();
        for (UpdateRequest req : pendingRequests) {
            pendingMap.putIfAbsent(req.getFieldLabel(), req.getNewValue());
        }

        List<FieldConfig> fieldConfigs = fieldConfigRepository.findAllByOrderByDisplayOrderAsc();
        Map<String, FieldConfig> configMap = new LinkedHashMap<>();
        for (FieldConfig fc : fieldConfigs) {
            configMap.put(fc.getFieldName().toLowerCase(), fc);
        }

        List<EmployeeProfileResponse.FieldDetail> details = buildFieldDetails(emp, configMap, pendingMap);

        boolean isConfirmActive = "true".equalsIgnoreCase(
                systemConfigRepository.findByConfigKey("IS_CONFIRM_FEATURE_ACTIVE")
                        .map(SystemConfig::getConfigValue).orElse("false")
        );
        Optional<Confirmation> confirmation = confirmationRepository.findByEmployeeId(employeeId);
        String confirmedAt = confirmation
                .map(c -> c.getConfirmedAt().format(DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm")))
                .orElse("");

        return EmployeeProfileResponse.builder()
                .baseInfo(EmployeeProfileResponse.BaseInfo.builder()
                        .id(emp.getEmployeeId())
                        .fullName(emp.getFullName())
                        .department(emp.getDepartment())
                        .positionCode(emp.getPositionCode())
                        .email(emp.getEmail())
                        .build())
                .details(details)
                .hasPending(!pendingMap.isEmpty())
                .confirmStatus(EmployeeProfileResponse.ConfirmStatus.builder()
                        .globalActive(isConfirmActive)
                        .userConfirmed(confirmation.isPresent())
                        .confirmedAt(confirmedAt)
                        .hasPending(!pendingMap.isEmpty())
                        .build())
                .build();
    }

    @Override
    @Transactional
    public void submitUpdateRequest(String employeeId, UpdateRequestDto dto) {
        Employee emp = employeeRepository.findByEmployeeId(employeeId)
                .orElseThrow(() -> new AppException(ErrorCode.USER_NOT_FOUND));

        String fieldLabel = dto.getFieldLabel().trim();
        String newVal = dto.getNewVal().trim();

        Optional<FieldConfig> fc = fieldConfigRepository.findByFieldNameIgnoreCase(fieldLabel);
        Map<String, FieldConfig> configMap = new LinkedHashMap<>();
        fc.ifPresent(f -> configMap.put(fieldLabel.toLowerCase(), f));

        // The current value and editability come from the database, never from the client
        EmployeeProfileResponse.FieldDetail field = buildFieldDetails(emp, configMap, Map.of()).stream()
                .filter(d -> d.getLabel().equals(fieldLabel))
                .findFirst()
                .orElseThrow(() -> new AppException(ErrorCode.INVALID_REQUEST));
        if (!field.isEditable()) {
            throw new AppException(ErrorCode.FORBIDDEN);
        }
        if (newVal.equals(field.getRawValue())) {
            throw new AppException(ErrorCode.INVALID_REQUEST);
        }
        validateNewValue(field.getKey(), newVal);

        boolean alreadyPending = updateRequestRepository
                .findByEmployeeIdAndStatusOrderByCreatedAtDesc(employeeId, Status.PENDING).stream()
                .anyMatch(r -> r.getFieldLabel().equals(fieldLabel));
        if (alreadyPending) {
            throw new AppException(ErrorCode.CONFLICT_DATA);
        }

        // Theo FieldConfig: 1 = optional (không bắt buộc file), 0 = required
        // Nếu không tìm thấy cấu hình (orElse), ta cũng nên mặc định là true để tránh lỗi
        boolean isOptional = fc.map(f -> f.getIsOptionalUpload() == 1).orElse(true);

        String fileUrl = "Không có tệp đính kèm";

        if (dto.getFileData() != null && !dto.getFileData().isBlank()) {
            // Có dữ liệu file thì upload bình thường
            fileUrl = minioService.uploadBase64(dto.getFileData(), dto.getFileMimeType(), dto.getFileName());
        } else {
            // Không có dữ liệu file, kiểm tra xem có bắt buộc không
            if (!isOptional) {
                // Nếu NOT optional (tức là bắt buộc) thì mới quăng lỗi
                throw new AppException(ErrorCode.INVALID_REQUEST);
            }
            // Nếu isOptional = true, code sẽ chạy tiếp xuống dưới và fileUrl giữ giá trị mặc định
        }

        UpdateRequest request = UpdateRequest.builder()
                .employeeId(employeeId)
                .employeeName(emp.getFullName())
                .fieldLabel(fieldLabel)
                .oldValue(field.getValue())
                .newValue(newVal)
                .fileUrl(fileUrl)
                .status(Status.PENDING)
                .build();

        updateRequestRepository.save(request);
        log.info("[UPDATE REQUEST] {} submitted update for field '{}'", employeeId, fieldLabel);
    }

    private void validateNewValue(String key, String value) {
        boolean valid = switch (key) {
            case "email", "personalEmail" -> value.matches("^[^\\s@<>]+@[^\\s@<>]+\\.[^\\s@<>]+$");
            case "birthDate", "startDate" -> {
                try {
                    LocalDate date = LocalDate.parse(value, DATE_FORM);
                    yield !"birthDate".equals(key) || date.isBefore(LocalDate.now());
                } catch (DateTimeParseException e) {
                    yield false;
                }
            }
            default -> true;
        };
        if (!valid) {
            throw new AppException(ErrorCode.INVALID_REQUEST);
        }
    }

    @Override
    @Transactional
    public void submitConfirmation(String employeeId) {
        if (confirmationRepository.existsByEmployeeId(employeeId)) {
            throw new AppException(ErrorCode.CONFLICT_DATA);
        }

        Employee emp = employeeRepository.findByEmployeeId(employeeId)
                .orElseThrow(() -> new AppException(ErrorCode.USER_NOT_FOUND));

        List<UpdateRequest> pending = updateRequestRepository
                .findByEmployeeIdAndStatusOrderByCreatedAtDesc(employeeId, Status.PENDING);
        if (!pending.isEmpty()) {
            throw new AppException(ErrorCode.INVALID_REQUEST);
        }

        confirmationRepository.save(Confirmation.builder()
                .employeeId(employeeId)
                .employeeName(emp.getFullName())
                .build());
    }

    private List<EmployeeProfileResponse.FieldDetail> buildFieldDetails(
            Employee emp,
            Map<String, FieldConfig> configMap,
            Map<String, String> pendingMap
    ) {
        List<EmployeeProfileResponse.FieldDetail> details = new ArrayList<>();

        addField(details, "Mã nhân viên", "employeeId", emp.getEmployeeId(), "text", true, configMap, pendingMap);
        addField(details, "Họ và tên", "fullName", emp.getFullName(), "text", true, configMap, pendingMap);
        addField(details, "Phòng", "department", emp.getDepartment(), "text", true, configMap, pendingMap);
        addField(details, "Mã vị trí", "positionCode", emp.getPositionCode(), "text", true, configMap, pendingMap);
        addField(details, "Email", "email", emp.getEmail(), "text", false, configMap, pendingMap);
        addField(details, "Email cá nhân", "personalEmail", emp.getPersonalEmail(), "text", false, configMap, pendingMap);
        addField(details, "Số điện thoại", "phone", emp.getPhone(), "text", false, configMap, pendingMap);
        addField(details, "CCCD", "idCard", emp.getIdCard(), "text", false, configMap, pendingMap);
        addDateField(details, "Ngày sinh", "birthDate", emp.getBirthDate(), configMap, pendingMap);
        addField(details, "Giới tính", "gender", emp.getGender(), "dropdown", false, configMap, pendingMap);
        addField(details, "Dân tộc", "ethnicity", emp.getEthnicity(), "dropdown", false, configMap, pendingMap);
        addField(details, "Tỉnh/TP thường trú", "province", emp.getProvince(), "dropdown", false, configMap, pendingMap);
        addField(details, "Phường/Xã thường trú", "district", emp.getDistrict(), "dropdown", false, configMap, pendingMap);
        addField(details, "Tỉnh/TP tạm trú", "tempProvince", emp.getTempProvince(), "dropdown", false, configMap, pendingMap);
        addField(details, "Phường/Xã tạm trú", "tempDistrict", emp.getTempDistrict(), "dropdown", false, configMap, pendingMap);
        addField(details, "Mã số thuế", "taxCode", emp.getTaxCode(), "text", false, configMap, pendingMap);
        addField(details, "Số tài khoản ngân hàng", "bankAccount", emp.getBankAccount(), "text", false, configMap, pendingMap);
        addField(details, "Tên ngân hàng", "bankName", emp.getBankName(), "dropdown", false, configMap, pendingMap);
        addField(details, "Mã BHXH", "insuranceCode", emp.getInsuranceCode(), "text", false, configMap, pendingMap);
        addDateField(details, "Ngày vào làm", "startDate", emp.getStartDate(), configMap, pendingMap);

        return details;
    }

    private void addField(
            List<EmployeeProfileResponse.FieldDetail> list,
            String label, String key, String value, String inputType,
            boolean forceEditable,
            Map<String, FieldConfig> configMap,
            Map<String, String> pendingMap
    ) {
        if (value == null) value = "";

        FieldConfig fc = configMap.get(label.toLowerCase());
        boolean isLocked = fc != null && fc.getIsLocked() == 1;
        boolean editable = !forceEditable && !isLocked;

        if ("employeeId".equals(key) || "fullName".equals(key) || "department".equals(key) || "positionCode".equals(key)) {
            editable = false;
        }

        if (fc != null && fc.getDropdownValues() != null && !fc.getDropdownValues().isBlank()) {
            inputType = "dropdown";
        }

        boolean isPending = pendingMap.containsKey(label);
        String pendingVal = isPending ? pendingMap.get(label) : "";

        list.add(EmployeeProfileResponse.FieldDetail.builder()
                .key(key)
                .label(label)
                .value(value)
                .rawValue(value)
                .editable(editable)
                .inputType(inputType)
                .pending(isPending)
                .pendingVal(pendingVal)
                .build());
    }

    private void addDateField(
            List<EmployeeProfileResponse.FieldDetail> list,
            String label, String key, java.time.LocalDate date,
            Map<String, FieldConfig> configMap,
            Map<String, String> pendingMap
    ) {
        String displayVal = date != null ? date.format(DATE_DISPLAY) : "";
        String formVal = date != null ? date.format(DATE_FORM) : "";

        FieldConfig fc = configMap.get(label.toLowerCase());
        boolean isLocked = fc != null && fc.getIsLocked() == 1;

        boolean isPending = pendingMap.containsKey(label);
        String pendingVal = isPending ? pendingMap.get(label) : "";

        list.add(EmployeeProfileResponse.FieldDetail.builder()
                .key(key)
                .label(label)
                .value(displayVal)
                .rawValue(formVal)
                .editable(!isLocked)
                .inputType("date")
                .pending(isPending)
                .pendingVal(pendingVal)
                .build());
    }
}
