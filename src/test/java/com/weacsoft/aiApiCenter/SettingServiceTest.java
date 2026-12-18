package com.weacsoft.aiApiCenter;

import com.weacsoft.aiApiCenter.app.model.Setting;
import com.weacsoft.aiApiCenter.app.service.SettingService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Setting 模型与 settings 表的软删除兼容性测试。
 * <p>
 * jaravel 0.1.3 的 BaseModel.softDeleting() 恒为 true（查询自动注入
 * deleted_at IS NULL），因此每张继承 BaseModel 的表都必须有 deleted_at 列。
 * settings 表若缺列，所有读写都会报 "no such column: settings.deleted_at"。
 * 本测试在真实 Spring 上下文 + 真实迁移建表后执行一次 put→get→delete 往返，
 * 任何缺列问题都会在此暴露。
 */
@SpringBootTest
@org.springframework.test.context.ActiveProfiles("test")
class SettingServiceTest {

    @Autowired
    private SettingService settingService;

    @Test
    @DisplayName("settings 表读写往返：put 后 get 可见新值，delete 后回默认（验证 deleted_at 列存在）")
    void settingRoundTrip() {
        String key = "test.probe." + System.nanoTime();
        try {
            // 1) 写入
            Setting saved = settingService.put(key, "42", "test", "探针");
            assertThat(saved).as("put 必须成功（缺 deleted_at 列会在此抛异常）").isNotNull();
            assertThat(saved.getId()).isNotNull();

            // 2) 读取：缓存路径
            assertThat(settingService.getInt(key, 0)).as("写入后立即可读").isEqualTo(42);

            // 3) 清缓存回源 DB（findByKey / all 都会注入 deleted_at IS NULL）
            settingService.invalidate();
            assertThat(settingService.getInt(key, 0)).as("回源 DB 后仍可读").isEqualTo(42);

            // 4) 模型静态查询（Setting.all / findByKey 均走软删除 scope）
            assertThat(Setting.findByKey(key)).as("findByKey 必须能查到").isNotNull();
            assertThat(Setting.all()).as("all() 必须包含该行").anyMatch(s -> key.equals(s.getKey()));

            // 5) 删除
            assertThat(settingService.delete(saved.getId())).as("delete 必须成功").isTrue();
            settingService.invalidate();
            assertThat(Setting.findByKey(key)).as("删除后查不到").isNull();
        } finally {
            settingService.invalidate();
        }
    }
}