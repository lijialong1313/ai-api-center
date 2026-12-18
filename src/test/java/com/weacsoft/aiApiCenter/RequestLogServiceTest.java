package com.weacsoft.aiApiCenter;

import com.weacsoft.aiApiCenter.app.model.RequestLog;
import com.weacsoft.aiApiCenter.app.service.RequestLogService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * request_logs 表软删除兼容性 + 统计查询测试。
 * <p>
 * jaravel 0.1.3 BaseModel.softDeleting() 恒为 true：record() 的 insert 与
 * StatsService 的统计 select 都会涉及 deleted_at 列。本测试验证落库→统计→清理
 * 全链路在真实建表后可用（record 内部 catch 了异常静默，故必须用「能查到行」
 * 来证明 insert 真的成功，而不是只看没抛异常）。
 */
@SpringBootTest
@org.springframework.test.context.ActiveProfiles("test")
class RequestLogServiceTest {

    @Autowired
    private RequestLogService requestLogService;

    @Test
    @DisplayName("record 落库成功（insert 涉及 deleted_at 列）且可被统计查询读到")
    void recordIsPersistedAndQueryable() {
        String sessionId = "rl-test-" + System.nanoTime();
        // record 失败会被静默 catch，所以用查询结果反证 insert 成功
        requestLogService.record(null, null, null, sessionId,
                RequestLog.OUTCOME_ADMITTED, 200, "gpu-test", 12L, 340L, false);

        List<RequestLog> found = RequestLog.self().newQuery()
                .where("session_id", sessionId)
                .get()
                .toObjectList();
        assertThat(found).as("record 必须真正落库（缺 deleted_at 列时 insert 会失败并被静默吞掉）")
                .hasSize(1);
        RequestLog row = found.get(0);
        assertThat(row.getOutcome()).isEqualTo(RequestLog.OUTCOME_ADMITTED);
        assertThat(row.getWaitMillis()).isEqualTo(12L);
        assertThat(row.getExecMillis()).isEqualTo(340L);
        assertThat(row.getId()).isNotNull();
    }

    @Test
    @DisplayName("purgeExpired 物理清理可用（delete 走软删除 scope 不报错）")
    void purgeExpiredRuns() {
        // 只验证调用不抛错且返回非负；新库无过期数据时应返回 0
        int deleted = requestLogService.purgeExpired();
        assertThat(deleted).isGreaterThanOrEqualTo(0);
    }
}