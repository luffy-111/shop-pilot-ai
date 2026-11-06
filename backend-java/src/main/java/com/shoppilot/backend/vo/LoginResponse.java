package com.shoppilot.backend.vo;

import com.fasterxml.jackson.annotation.JsonProperty;

public record LoginResponse(@JsonProperty("access_token") String accessToken,
                            @JsonProperty("token_type") String tokenType,
                            @JsonProperty("expires_in") long expiresIn, UserView user) {
    @Override
    public String toString() {
        return "LoginResponse[accessToken=[已脱敏], tokenType=" + tokenType + ", expiresIn=" + expiresIn + "]";
    }
}
