package com.videoplatform.contracts.jms;

import com.fasterxml.jackson.annotation.JsonInclude;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record JobParameters(Integer width, Integer height) {
}
