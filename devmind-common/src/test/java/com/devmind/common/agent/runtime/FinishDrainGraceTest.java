package com.devmind.common.agent.runtime;

import com.devmind.common.agent.InputFile;
import com.devmind.common.agent.InputImage;
import com.devmind.common.agent.SessionEvent;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * finish 兜底强杀宽限：默认 20s 之外支持自定义宽限——one-shot 关 stdin 后 claude
 * 仍需完成当前回合（大提示词分钟级），宽限不足会把正常回合强杀成 FAILED
 * （194 实测知识分析 one-shot 翻车点，SessionOneShotRunner 传 业务超时+60s）。
 */
class FinishDrainGraceTest {

    /** alive 恒真直到 destroyTree 的假运行时：doFinish 后进程永不自退，模拟回合中的 claude。 */
    private static class FakeRuntime extends AbstractSessionRuntime {
        final AtomicBoolean finished = new AtomicBoolean();
        final AtomicBoolean destroyed = new AtomicBoolean();

        FakeRuntime() {
            super("s1", (sessionId, ev) -> { }, new RuntimeListener() {
                @Override
                public void onStateChange(String sessionId, SessionState state, SessionEvent stateEvent) {
                }

                @Override
                public void onExit(String sessionId, int exitCode, boolean success, String summary) {
                }
            }, RuntimeSettings.defaults());
        }

        @Override
        protected void sendUserMessage(String text, List<InputImage> images, List<InputFile> files) {
        }

        @Override
        protected void sendPermissionResult(String requestId, boolean accepted, String scope) {
        }

        @Override
        protected void doFinish() {
            finished.set(true);
        }

        @Override
        protected void destroyTree() {
            destroyed.set(true);
        }

        @Override
        protected boolean alive() {
            return !destroyed.get();
        }
    }

    @Test
    void customDrainKillsAfterGraceWhenAgentNeverExits() throws Exception {
        FakeRuntime rt = new FakeRuntime();
        rt.finish(1);
        assertTrue(rt.finished.get(), "doFinish 要立即执行（关 stdin）");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!rt.destroyed.get() && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertTrue(rt.destroyed.get(), "1s 宽限到点必须兜底强杀");
    }

    @Test
    void longGraceDoesNotKillBeforeDeadline() throws Exception {
        FakeRuntime rt = new FakeRuntime();
        rt.finish(600);
        Thread.sleep(2000);
        assertFalse(rt.destroyed.get(), "宽限未到不得强杀（one-shot 大回合需要分钟级宽限）");
        assertTrue(rt.finished.get());
    }

    @Test
    void defaultFinishKeepsShortDrain() throws Exception {
        FakeRuntime rt = new FakeRuntime();
        rt.finish();
        Thread.sleep(1000);
        assertFalse(rt.destroyed.get(), "默认 20s 宽限未到不得强杀");
        assertTrue(rt.finished.get());
    }
}
