package com.shoppilot.backend.vo;

import com.fasterxml.jackson.annotation.JsonProperty;

public record LogoutResponse(@JsonProperty("logged_out") boolean loggedOut) { }
