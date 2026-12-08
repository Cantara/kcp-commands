package com.cantara.kcp.commands.model;

import java.util.List;

public record OutputSchema(
        boolean enableFilter,
        List<NoisePattern> noisePatterns,
        int maxLines,                  // 0 = unlimited
        String truncationMessage,      // nullable
        Boolean exitStatusMatters      // nullable: this manifest does not say
) {
    public OutputSchema(boolean enableFilter, List<NoisePattern> noisePatterns, int maxLines, String truncationMessage) {
        this(enableFilter, noisePatterns, maxLines, truncationMessage, null);
    }
}
