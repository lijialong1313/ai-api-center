package com.weacsoft.aiApiCenter;

import com.weacsoft.aiApiCenter.app.scheduler.AdmissionState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 会话名额回滚边界回归测试（W51 白盒复查缺陷①）。
 * <p>
 * {@code tryAcquire} 第 2 步取后端槽位失败时，仅当本次请求确实取得了会话名额
 * （{@code sessionAcquired[0] == true}）才允许回滚，否则会误扣其他在途请求的
 * 会话计数，导致实际并发突破 {@code sessionLimit}。
 */
class AdmissionStateSessionRollbackTest {

    @Test
    @DisplayName("后端容量为 0 时不得误扣同一会话其他在途请求的名额")
    void zeroCapacityDoesNotRollbackOthersSessionQuota() {
        AdmissionState state = new AdmissionState();
        state.setCapacity("b-ok", 2);
        assertThat(state.tryAcquire("r1", "s1", 1, "b-ok")).isTrue();
        assertThat(state.sessionInflight("s1")).isEqualTo(1);

        // r2 与 s1 同会话，但会话名额已满（根本没占名额），且后端容量=0
        assertThat(state.tryAcquire("r2", "s1", 1, "b-zero")).isFalse();
        assertThat(state.sessionInflight("s1")).isEqualTo(1);
        assertThat(state.occupancyOf("r2")).isNull();

        state.release("r1");
        assertThat(state.sessionInflight("s1")).isEqualTo(0);
    }

    @Test
    @DisplayName("未启用会话限制时后端失败不得影响任何会话计数")
    void noSessionAcquiredNeverTouchesSessionCount() {
        AdmissionState state = new AdmissionState();
        state.setCapacity("b-ok", 2);
        assertThat(state.tryAcquire("r1", "s1", 1, "b-ok")).isTrue();

        // sessionLimit<=0 与 sessionId 为空：本次请求都未占会话名额
        assertThat(state.tryAcquire("r2", "s1", 0, "b-zero")).isFalse();
        assertThat(state.tryAcquire("r3", null, 1, "b-zero")).isFalse();
        assertThat(state.tryAcquire("r4", "  ", 1, "b-zero")).isFalse();
        assertThat(state.sessionInflight("s1")).isEqualTo(1);
        assertThat(state.occupancyOf("r2")).isNull();
    }

    @Test
    @DisplayName("已取得会话名额但后端槽位满时仍须正确回滚本次名额")
    void acquiredSessionIsRolledBackWhenBackendFull() {
        AdmissionState state = new AdmissionState();
        state.setCapacity("b-full", 1);
        assertThat(state.tryAcquire("r1", "s1", 1, "b-full")).isTrue();

        // r2 取得 s1 的第 2 个名额（limit=2），但后端已满 → 必须回滚刚占的 1 个名额
        assertThat(state.tryAcquire("r2", "s1", 2, "b-full")).isFalse();
        assertThat(state.sessionInflight("s1")).isEqualTo(1);
        assertThat(state.occupancyOf("r2")).isNull();
    }
}
