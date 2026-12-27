package org.scholarflow.processing.quality;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.scholarflow.processing.api.MatchCandidate.EvidenceLevel;
import org.scholarflow.processing.quality.AnnotationPredictionExport.Prediction;

/** 常规回归只核对推荐与人工复核的等级映射；文件导出由显式入口执行。 */
class AnnotationPredictionTest {
    @Test
    void conflictRequiresReviewWithoutRecommendingSameObject() {
        assertThat(AnnotationPredictionExport.classify(EvidenceLevel.CONFLICT))
                .isEqualTo(new Prediction(false, true));
        assertThat(AnnotationPredictionExport.classify(EvidenceLevel.HIGH))
                .isEqualTo(new Prediction(true, true));
        assertThat(AnnotationPredictionExport.classify(EvidenceLevel.INDEPENDENT))
                .isEqualTo(new Prediction(false, false));
    }
}
