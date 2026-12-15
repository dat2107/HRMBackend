package com.toto.backend.service.impl;

import com.toto.backend.exception.AppException;
import com.toto.backend.exception.ErrorCode;
import java.net.URI;
import com.toto.backend.service.MinioService;
import io.minio.*;
import io.minio.http.Method;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Service
@RequiredArgsConstructor
@Slf4j
public class MinioServiceImpl implements MinioService {

    private final MinioClient minioClient;

    @Value("${minio.bucket}")
    private String bucket;

    private static final int MAX_UPLOAD_BYTES = 5 * 1024 * 1024;
    private static final long MAX_EXCEL_BYTES = 50L * 1024 * 1024;

    @Override
    public String uploadMultipartFile(MultipartFile file, String folder) {
        try {
            if (file == null || file.isEmpty()) {
                throw new IllegalArgumentException("File không được trống");
            }
            if (file.getSize() > MAX_EXCEL_BYTES) {
                throw new IllegalArgumentException("File quá lớn (Tối đa 50MB)");
            }
            String originalName = file.getOriginalFilename() != null ? file.getOriginalFilename() : "file";
            String ext = originalName.contains(".")
                    ? originalName.substring(originalName.lastIndexOf('.'))
                    : "";
            String objectName = folder + "/" + UUID.randomUUID() + ext;
            String contentType = file.getContentType() != null ? file.getContentType() : "application/octet-stream";

            try (InputStream stream = file.getInputStream()) {
                minioClient.putObject(PutObjectArgs.builder()
                        .bucket(bucket)
                        .object(objectName)
                        .stream(stream, file.getSize(), -1)
                        .contentType(contentType)
                        .build());
            }

            return getPresignedUrl(objectName);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            log.error("[MINIO] Multipart upload failed: {}", e.getMessage());
            throw new RuntimeException("File upload failed");
        }
    }

    @Override
    public String uploadBase64(String base64Data, String mimeType, String originalFilename) {
        byte[] bytes = decodeAndValidate(base64Data, mimeType);
        try {
            String ext = getExtension(mimeType);
            String objectName = "uploads/" + UUID.randomUUID() + "." + ext;

            try (InputStream stream = new ByteArrayInputStream(bytes)) {
                minioClient.putObject(PutObjectArgs.builder()
                        .bucket(bucket)
                        .object(objectName)
                        .stream(stream, bytes.length, -1)
                        .contentType(mimeType)
                        .build());
            }

            return getPresignedUrl(objectName);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            log.error("[MINIO] Upload failed: {}", e.getMessage());
            throw new RuntimeException("File upload failed");
        }
    }

    @Override
    public String getPresignedUrl(String objectName) {
        try {
            return minioClient.getPresignedObjectUrl(
                    GetPresignedObjectUrlArgs.builder()
                            .method(Method.GET)
                            .bucket(bucket)
                            .object(objectName)
                            .expiry(1, TimeUnit.HOURS)
                            .build()
            );
        } catch (Exception e) {
            log.error("[MINIO] Get URL failed: {}", e.getMessage());
            return "";
        }
    }

    @Override
    public String refreshUrl(String storedUrl) {
        if (storedUrl == null || !storedUrl.startsWith("http")) return storedUrl;
        String prefix = "/" + bucket + "/";
        String path = URI.create(storedUrl).getPath();
        return path.startsWith(prefix) ? getPresignedUrl(path.substring(prefix.length())) : storedUrl;
    }

    // The declared type is client-controlled, so the file signature has to match it
    private byte[] decodeAndValidate(String base64Data, String mimeType) {
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(base64Data);
        } catch (IllegalArgumentException e) {
            throw new AppException(ErrorCode.INVALID_FILE);
        }
        int[] signature = switch (mimeType == null ? "" : mimeType) {
            case "image/jpeg", "image/jpg" -> new int[]{0xFF, 0xD8, 0xFF};
            case "image/png" -> new int[]{0x89, 0x50, 0x4E, 0x47};
            case "application/pdf" -> new int[]{0x25, 0x50, 0x44, 0x46};
            default -> null;
        };
        if (signature == null || bytes.length < signature.length || bytes.length > MAX_UPLOAD_BYTES) {
            throw new AppException(ErrorCode.INVALID_FILE);
        }
        for (int i = 0; i < signature.length; i++) {
            if ((bytes[i] & 0xFF) != signature[i]) throw new AppException(ErrorCode.INVALID_FILE);
        }
        return bytes;
    }

    private String getExtension(String mimeType) {
        return switch (mimeType) {
            case "image/jpeg", "image/jpg" -> "jpg";
            case "image/png" -> "png";
            case "application/pdf" -> "pdf";
            default -> "bin";
        };
    }
}
