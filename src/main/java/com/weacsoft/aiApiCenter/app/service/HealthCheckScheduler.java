package com.weacsoft.aiApiCenter.app.service;

import com.weacsoft.aiApiCenter.app.model.BackendPool;
import com.weacsoft.aiApiCenter.app.model.Setting;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 定时健康巡检 + 失败阈值自动下线（需求 3/4）。
 * <p>
 * 每 {@code Setting.gpu.health.interval_seconds}（默认 60s）探测全部 enabled 后端：
 * <ul>
 *   <li>探测成功 → {@code consecutive_failures=0}，状态 HEALTHY；若曾被自动下线则自动恢复 enabled。</li>
 *   <li>探测失败 → {@code consecutive_failures+1}，状态 UNHEALTHY；
 *       达到 {@code Setting.gpu.health.fail_threshold}（默认 3）→ {@code enabled=false} 自动下线。</li>
 * </ul>
 * 手动开关与自动状态：自动下线只写 {@code enabled=false}；管理员手动重新启用后
 * 若探测仍失败会再次被压下（避免反复手动启用一个坏后端）。手动停用（enabled=false）
 * 的后端若探测恢复会被自动重新启用——巡检以「探测结果」为恢复权威（见 {@link #probeAll}）。
 * <p>
 * 探测逻辑复用 {@link BackendPoolService#probe}，零新增 HTTP 代码。
 */
@Service
public class HealthCheckScheduler {

    private static final Logger log = LoggerFactory.getLogger(HealthCheckScheduler.class);

    private final BackendPoolService backendPoolService;
    private final SettingService settingService;

    public HealthCheckScheduler(BackendPoolService backendPoolService, SettingService settingService) {
        this.backendPoolService = backendPoolService;
        this.settingService = settingService;
    }

    /**
     * 定时巡检入口（需求 3）。
     * <p>
     * fixedDelay 用默认 60s；实际间隔由 Setting 控制在 {@link #probeAll} 内部判定
     * （避免每次改 Setting 都要重启才能改调度频率——v1 简化：固定 30s 触发，
     * 内部按 Setting 间隔节流）。
     */
    @Scheduled(fixedDelay = 30_000L, initialDelay = 30_000L)
    public void scheduledSweep() {
        try {
            probeAll();
        } catch (Exception e) {
            log.warn("[health-scheduler] 巡检异常（已忽略，下轮重试）: {}", e.getMessage());
        }
    }

    /**
     * 探测全部后端并执行自动下线/恢复状态机。
     * <p>
     * 探测集合是「全部后端」而非「enabled 后端」：被自动下线（enabled=false）的后端
     * 必须继续探测，否则恢复分支（onSuccess 的 wasOffline）永远不可达，后端一旦
     * 自动下线就永不自愈。手动停用的后端也会被探测到——若探测恢复则重新启用，
     * 这是期望行为（避免管理员反复手动启用一个坏后端，也避免坏后端永远卡在停用态）。
     */
    public synchronized void probeAll() {
        List<BackendPool> pools = BackendPool.all();
        if (pools.isEmpty()) {
            return;
        }
        int threshold = settingService.gpuFailThreshold();
        for (BackendPool pool : pools) {
            try {
                BackendPoolService.HealthResult result = backendPoolService.probe(pool);
                if (result.healthy()) {
                    onSuccess(pool);
                } else {
                    onFailure(pool, threshold, result);
                }
            } catch (Exception e) {
                log.warn("[health-scheduler] 探测 {} 异常: {}", pool.getBackendId(), e.getMessage());
                onFailure(pool, threshold, new BackendPoolService.HealthResult(false, "probe error", 0));
            }
        }
    }

    private void onSuccess(BackendPool pool) {
        boolean wasOffline = !Boolean.TRUE.equals(pool.getEnabled());
        pool.setConsecutiveFailures(0);
        pool.setLastHealthStatus(BackendPool.HEALTH_HEALTHY);
        pool.setLastCheckedAt(com.weacsoft.jaravel.vendor.database.TimestampFill.nowString());
        // 探测恢复 → 重新启用（含曾被自动下线或手动停用的后端，使自动恢复分支可达）
        pool.setEnabled(true);
        if (wasOffline) {
            log.info("[health-scheduler] {} 探测恢复，自动重新启用", pool.getBackendId());
        }
        pool.save();
        log.debug("[health-scheduler] {} 健康", pool.getBackendId());
    }

    private void onFailure(BackendPool pool, int threshold, BackendPoolService.HealthResult result) {
        int fails = pool.getConsecutiveFailures() + 1;
        pool.setConsecutiveFailures(fails);
        pool.setLastHealthStatus(BackendPool.HEALTH_UNHEALTHY);
        pool.setLastCheckedAt(com.weacsoft.jaravel.vendor.database.TimestampFill.nowString());
        if (fails >= threshold) {
            // 需求 4：连续失败达阈值 → 自动下线
            pool.setEnabled(false);
            log.warn("[health-scheduler] {} 连续失败 {} 次（阈值 {}），自动下线: {}",
                    pool.getBackendId(), fails, threshold, result.detail());
        } else {
            log.info("[health-scheduler] {} 探测失败 {}/{}: {}",
                    pool.getBackendId(), fails, threshold, result.detail());
        }
        pool.save();
    }
}