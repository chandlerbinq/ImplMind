package com.implmind.server.kb.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record CreateKbRequest(
    @NotBlank @Size(max = 100) String name,
    @Size(max = 2000) String description,
    @Size(max = 100) String customerName) {}
