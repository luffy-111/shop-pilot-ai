package com.shoppilot.backend.common.response;

import java.util.List;

public record ValidationErrorData(List<FieldViolation> fields) {
    public ValidationErrorData {
        fields = List.copyOf(fields);
    }
}
