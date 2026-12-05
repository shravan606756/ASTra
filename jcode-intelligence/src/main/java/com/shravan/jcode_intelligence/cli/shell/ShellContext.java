package com.shravan.jcode_intelligence.cli.shell;

import com.shravan.jcode_intelligence.dto.response.BenchmarkResponse;

public class ShellContext {
    private String currentRepository;
    private BenchmarkResponse lastBenchmarkResponse;

    public String getCurrentRepository() {
        return currentRepository;
    }

    public void setCurrentRepository(String currentRepository) {
        this.currentRepository = currentRepository;
    }

    public BenchmarkResponse getLastBenchmarkResponse() {
        return lastBenchmarkResponse;
    }

    public void setLastBenchmarkResponse(BenchmarkResponse lastBenchmarkResponse) {
        this.lastBenchmarkResponse = lastBenchmarkResponse;
    }
}
