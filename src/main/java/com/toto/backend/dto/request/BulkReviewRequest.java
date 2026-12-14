package com.toto.backend.dto.request;

import lombok.Data;

import java.util.List;

@Data
public class BulkReviewRequest {
    private List<Long> requestIds;
    private String adminNote;
}
