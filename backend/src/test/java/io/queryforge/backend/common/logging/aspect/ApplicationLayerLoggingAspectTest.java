package io.queryforge.backend.common.logging.aspect;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ExtendWith(OutputCaptureExtension.class)
class ApplicationLayerLoggingAspectTest {

    private static final String QUESTION = "fixture question";
    private final InnerService inner = proxy(new InnerService());
    private final OuterService outer = proxy(new OuterService(inner));

    @Test
    void logsCallsWithoutArgumentsAndResults(CapturedOutput output) {
        assertThat(outer.ask(QUESTION)).contains(QUESTION);

        assertThat(output).contains("OuterService.ask started", "InnerService.answer finished", "OuterService.ask finished")
                .doesNotContain("InnerService.answer started", QUESTION);
    }

    @Test
    void logsTheStackTraceOnlyAtTheOutermostCall(CapturedOutput output) {
        assertThatThrownBy(() -> outer.ask(null)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> inner.answer(null)).isInstanceOf(IllegalArgumentException.class);

        assertThat(output.getOut().lines().filter(line -> line.startsWith("java.lang.")))
                .containsExactly("java.lang.IllegalStateException: outer", "java.lang.IllegalArgumentException: inner");
        assertThat(output).contains("InnerService.answer failed", "with IllegalArgumentException",
                "Caused by: java.lang.IllegalArgumentException: inner");
    }

    private <T> T proxy(T target) {
        AspectJProxyFactory factory = new AspectJProxyFactory(target);
        factory.setProxyTargetClass(true);
        factory.addAspect(new ApplicationLayerLoggingAspect());
        return factory.getProxy();
    }

    static class InnerService {

        public String answer(String question) {
            if (question == null) {
                throw new IllegalArgumentException("inner");
            }
            return "answer to " + question;
        }
    }

    static class OuterService {

        private final InnerService inner;

        OuterService() {
            this(null);
        }

        OuterService(InnerService inner) {
            this.inner = inner;
        }

        public String ask(String question) {
            try {
                return inner.answer(question);
            } catch (IllegalArgumentException exception) {
                throw new IllegalStateException("outer", exception);
            }
        }
    }
}
