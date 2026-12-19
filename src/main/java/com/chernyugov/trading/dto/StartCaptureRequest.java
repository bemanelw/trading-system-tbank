package com.chernyugov.trading.dto;

import java.util.List;

public record StartCaptureRequest(List<String> instruments, boolean stockFutures) {}
