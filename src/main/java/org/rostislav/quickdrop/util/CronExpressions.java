package org.rostislav.quickdrop.util;

import org.slf4j.Logger;
import org.springframework.scheduling.support.CronExpression;

public final class CronExpressions {

    private CronExpressions() {
    }

    /**
     * @return {@code expression} if it parses, otherwise {@code fallback}, so that an unusable
     *         stored value cannot fail startup
     */
    public static String orDefault(String expression, String fallback, Logger logger) {
        if (CronExpression.isValidExpression(expression)) {
            return expression;
        }
        logger.warn("Invalid cron expression '{}'; using '{}' instead", expression, fallback);
        return fallback;
    }
}
