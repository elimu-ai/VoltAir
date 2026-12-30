package ai.elimu.voltair;

import java.util.concurrent.TimeUnit;

/**
 * Same calculation as {@code ai.elimu.model.v2.srs.SpacedRepetitionHelper} in
 * https://github.com/elimu-ai/model, which Kukariri uses.
 */
final class SpacedRepetitionHelper {

    /** Content with a recall probability at or above this value is considered memorized. */
    static final float MASTERY_THRESHOLD = 0.80f;

    private SpacedRepetitionHelper() {
    }

    /**
     * @brief Calculates the probability that the student can still recall the content.
     * @param numberOfCorrectInSequence The number of most recent assessments that were all
     * answered correctly
     * @param millisSinceMostRecentAssessment Time passed since the most recent assessment
     * @return A value in the range [0.0, 1.0]
     */
    static float getRecallProbability(int numberOfCorrectInSequence,
            long millisSinceMostRecentAssessment) {
        if (numberOfCorrectInSequence == 0) {
            return 0.0f;
        }
        double forgettingRate = 0.05 / Math.pow(2.0, numberOfCorrectInSequence - 1);
        long minutes = TimeUnit.MILLISECONDS.toMinutes(millisSinceMostRecentAssessment);
        return (float) Math.pow(1.0 - forgettingRate, minutes);
    }
}
