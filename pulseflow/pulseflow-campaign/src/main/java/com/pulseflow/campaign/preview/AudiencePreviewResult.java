package com.pulseflow.campaign.preview;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Result of {@link AudiencePreviewService#preview}.
 *
 * <p>{@code calculationMode} tells the frontend whether the count is a real
 * count (SNAPSHOT) or an estimate (ESTIMATE). {@code dataVersion} is the query
 * minute, not a profile timestamp or immutable audience identifier.</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AudiencePreviewResult {

    /** Null when the preview could not be computed. */
    private Long estimatedCount;
    private LocalDateTime calculatedAt;
    private String dataVersion;
    /** SNAPSHOT (real count via SQL) or ESTIMATE (sampled). v1 always SNAPSHOT. */
    private String calculationMode;
    private List<String> warnings;
}
