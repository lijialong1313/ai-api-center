package com.weacsoft.aiApiCenter.app.service;

import com.weacsoft.aiApiCenter.app.model.ApiKey;
import com.weacsoft.aiApiCenter.app.model.AdminUser;
import com.weacsoft.jaravel.vendor.database.TimestampFill;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 用户与权重管理服务（需求 5/8）。
 * <p>
 * 需求 8 双层权重：effective = user.weight + key.weight，各 0-9。
 * 本服务负责用户列表、用户→Key 归属展示、权重调整（管理员侧）。
 * <p>
 * 权重语义（需求 8 拍板，与架构师评审对齐）：
 * <ul>
 *   <li>weight=0 表示「无额外份额」而非停用——停用由 {@code enabled} 独占。</li>
 *   <li>服务层钳制 0-9（超出截断），不再把 &lt;=0 纠正为 1。</li>
 *   <li>用户侧任何页面不渲染 weight 字段（需求 8：用户不可见任何权重）。</li>
 * </ul>
 */
@Service
public class UserAdminService {

    private static final Logger log = LoggerFactory.getLogger(UserAdminService.class);

    private final SchedulerConfigCache configCache;

    public UserAdminService(SchedulerConfigCache configCache) {
        this.configCache = configCache;
    }

    /** 权重下限 */
    public static final int WEIGHT_MIN = 0;
    /** 权重上限 */
    public static final int WEIGHT_MAX = 9;

    /** 全部用户（管理员列表） */
    public List<AdminUser> listUsers() {
        return AdminUser.all();
    }

    /** 某用户名下的 Key（需求 5：管理员从用户看他申请的 Key） */
    public List<ApiKey> keysOf(Long userId) {
        return ApiKey.byOwner(userId);
    }

    /** 调整用户权重（0-9 钳制；null=不改） */
    public AdminUser updateUserWeight(Long userId, Integer weight) {
        AdminUser user = AdminUser.findById(userId);
        if (user == null) {
            return null;
        }
        if (weight != null) {
            user.setWeight(clampWeight(weight));
        }
        user.setUpdatedAt(TimestampFill.nowString());
        AdminUser saved = user.save();
        // 用户权重变化会影响其名下全部 Key 的有效权重（需求 8 双层求和），
        // 必须立即失效调度缓存，否则调度器最长 10s 仍用旧权重。
        configCache.invalidateWeights();
        log.info("[user-admin] 调整用户权重: id={} weight={}", userId, user.getWeight());
        return saved;
    }

    /** 调整 Key 权重（0-9 钳制） */
    public ApiKey updateKeyWeight(Long keyId, Integer weight) {
        ApiKey key = ApiKey.findById(keyId);
        if (key == null) {
            return null;
        }
        if (weight != null) {
            key.setWeight(clampWeight(weight));
        }
        key.setUpdatedAt(TimestampFill.nowString());
        ApiKey saved = key.save();
        // Key 权重变化直接影响调度份额，立即失效缓存（与 ApiKeyService.update 一致）。
        configCache.invalidateWeights();
        log.info("[user-admin] 调整 Key 权重: id={} weight={}", keyId, key.getWeight());
        return saved;
    }

    /**
     * 有效权重 = user.weight + key.weight（需求 8 双层求和）。
     * <p>
     * 两层各自已钳 [0,9]（{@link #clampWeight}），和的最大值为 18——与调度权威路径
     * {@code SchedulerConfigCache.reload()} 的 {@code Math.min(18, kw+uw)} 口径一致。
     * 注意：此方法只做「求和」不再钳到 [0,9]——若把和钳到 9，展示值会与调度器实际
     * 使用的权重不符（调度按 [0,18] 份额分配）。
     */
    public int effectiveWeight(ApiKey key) {
        if (key == null) {
            return 0;
        }
        int kw = key.getWeight() == null ? 0 : key.getWeight();
        int uw = 0;
        if (key.getOwnerId() != null) {
            AdminUser owner = AdminUser.findById(key.getOwnerId());
            uw = owner != null ? owner.effectiveWeight() : 0;
        }
        return Math.max(0, kw + uw);
    }

    /** 权重钳制到 0-9 */
    public static int clampWeight(int w) {
        return Math.max(WEIGHT_MIN, Math.min(WEIGHT_MAX, w));
    }

    /** 用户简要信息（管理员列表用，不含敏感字段） */
    public record UserBrief(Long id, String staffNo, String name, String college,
                            String role, Boolean enabled, Integer weight, String lastLoginAt) {
        public static UserBrief from(AdminUser u) {
            return new UserBrief(u.getId(), u.getStaffNo(), u.getName(), u.getCollege(),
                    u.getRole(), u.getEnabled(), u.getWeight(), u.getLastLoginAt());
        }

        // jblade 的 $u->xxx 语法走 getProperty()：先试 getXxx()/isXxx()，再试同名字段。
        // Java record 的访问器是 id()/name() 而非 getId()/getName()，字段又是 private，
        // 故必须补标准 JavaBean getter，否则模板渲染 500（jblade 模板函数未注册）。
        public Long getId() { return id; }
        public String getStaffNo() { return staffNo; }
        public String getName() { return name; }
        public String getCollege() { return college; }
        public String getRole() { return role; }
        public Boolean getEnabled() { return enabled; }
        public Integer getWeight() { return weight; }
        public String getLastLoginAt() { return lastLoginAt; }
    }

    /** 用户列表转简要信息 */
    public List<UserBrief> listUserBriefs() {
        return listUsers().stream().map(UserBrief::from).toList();
    }

    /**
     * 用户→Key 映射（需求 5：管理员从用户看其 Key）。
     * <p>
     * 一次 IN 查询取回全部 Key 后内存分组，避免逐用户 byOwner 的 N+1 查询
     * （用户页每次渲染都走这里；用户数 × 每用户一次查询在 MySQL 下明显放大延迟）。
     */
    public Map<Long, List<ApiKey>> keysByUser() {
        Map<Long, List<ApiKey>> map = new HashMap<>();
        for (AdminUser u : listUsers()) {
            map.put(u.getId(), new ArrayList<>());
        }
        ApiKey.self().newQuery()
                .where("owner_id", "in", map.keySet())
                .get()
                .toObjectList()
                .forEach(k -> map.get(k.getOwnerId()).add(k));
        return map;
    }
}
