package com.mayank.orchestrator.infrastructure.approval;

import com.mayank.orchestrator.engine.governance.ApprovalProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Selects the {@link ApprovalProvider} at startup. Default is the human gate
 * ({@link ConsoleApprovalProvider}) when a TTY is present; auto-approval is opt-in via
 * {@code APPROVAL_MODE=auto} (or {@code --auto-approve}). When stdin is non-interactive and auto is
 * not set, {@link FailFastApprovalProvider} makes the run fail loudly instead of safe-stopping
 * silently. The selection ({@link #select}) and mode parsing ({@link #isAutoMode}) are pure so they
 * are testable without real stdin.
 */
@Configuration
public class ApprovalConfig {

    private static final Logger log = LoggerFactory.getLogger(ApprovalConfig.class);

    @Bean
    public ApprovalProvider approvalProvider(Environment environment) {
        boolean autoMode = isAutoMode(environment);
        boolean interactiveTty = System.console() != null;
        ApprovalProvider provider = select(autoMode, interactiveTty);
        log.info("Approval provider selected: {} (autoMode={}, interactiveTty={})",
                provider.getClass().getSimpleName(), autoMode, interactiveTty);
        return provider;
    }

    /** Auto-approval is opt-in: {@code APPROVAL_MODE=auto}, {@code orchestrator.approval.mode=auto}, or {@code --auto-approve}. */
    static boolean isAutoMode(Environment environment) {
        return "auto".equalsIgnoreCase(environment.getProperty("APPROVAL_MODE", ""))
                || "auto".equalsIgnoreCase(environment.getProperty("orchestrator.approval.mode", ""))
                || environment.containsProperty("auto-approve");
    }

    /**
     * auto → machine approver; else interactive TTY → human console gate; else (non-interactive,
     * no auto) → fail-fast (loud, never a silent rejection).
     */
    static ApprovalProvider select(boolean autoMode, boolean interactiveTty) {
        if (autoMode) {
            return new AutoApprovalProvider();
        }
        if (interactiveTty) {
            return new ConsoleApprovalProvider();
        }
        return new FailFastApprovalProvider();
    }
}
