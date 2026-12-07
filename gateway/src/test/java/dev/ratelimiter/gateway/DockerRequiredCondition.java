package dev.ratelimiter.gateway;

import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.testcontainers.DockerClientFactory;

/**
 * Skips Docker-backed tests on machines without Docker, but never in CI (GitHub sets
 * {@code CI=true}): there a missing Docker must fail the build, not silently skip it.
 * Registered via {@code @ExtendWith}, which (unlike {@code @DisabledIf}) is inherited by subclasses.
 */
class DockerRequiredCondition implements ExecutionCondition {

    @Override
    public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
        if (System.getenv("CI") != null || DockerClientFactory.instance().isDockerAvailable()) {
            return ConditionEvaluationResult.enabled("Docker available or running in CI");
        }
        return ConditionEvaluationResult.disabled("Docker not available; runs in CI");
    }
}
