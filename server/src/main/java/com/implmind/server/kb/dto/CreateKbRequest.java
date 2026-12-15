package com.implmind.server.kb.dto;

import com.implmind.server.common.validation.CleanText;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record CreateKbRequest(
    @NotBlank @Size(max = 100) @CleanText String name,
    @Size(max = 2000) @CleanText String description,
    @Size(max = 100) @CleanText String customerName) {}
