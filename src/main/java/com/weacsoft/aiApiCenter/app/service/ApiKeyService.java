package com.weacsoft.aiApiCenter.app.service;

import com.weacsoft.aiApiCenter.app.model.ApiKey;
import com.weacsoft.jaravel.vendor.database.TimestampFill;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;

/**
 * API Key 管理（文档 §5.2）。
 * <p>
 * 鉴权按 {@code key_hash}（SHA-256）查询；{@code key_value} 存明文，
 * 供后台随时查看与复制。界面默认打码，日志不输出该字段。
 * <p>
 * 权重或启停状态变更后调用 {@link SchedulerConfigCache#invalidateWeights()}，
 * 使调度器立即读到新配置。
 */
@Service
public class ApiKeyService {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyService.class);

    /** Key 明文前缀，便于在日志/配置里识别这是本系统颁发的 Key */
    private static final String KEY_PREFIX = "sk-ac-";

    private static final SecureRandom RANDOM = new SecureRandom();

    private final SchedulerConfigCache configCache;

    public ApiKeyService(SchedulerConfigCache configCache) {
        this.configCache = configCache;
    }

    /**
     * 新建一个 Key。
     *
     * @param label  可读名称
     * @param weight 相对权重（0-9 钳制；0=无额外份额但仍可调度，停用由 enabled 独占）
     * @return 新建结果，{@code plaintext} 为明文
     */
    public CreatedKey create(String label, int weight) {
        return create(label, weight, 0);
    }

    /**
     * 新建 Key（带等级）。
     *
     * @param label  名称
     * @param weight 权重（0-9 钳制，见 {@link UserAdminService#clampWeight}）
     * @param level  等级，数值越大等级越高；用于分级调度
     * @return 新建结果
     */
    public CreatedKey create(String label, int weight, int level) {
        return create(label, weight, level, 1);
    }

    /**
     * 新建 Key（带等级与会话并发上限）。
     *
     * @param label       名称
     * @param weight      权重
     * @param level       等级，数值越大等级越高；用于分级调度
     * @param concurrency 会话并发上限（&lt;1 会被纠正为 1，即严格串行）
     * @return 新建结果
     */
    public CreatedKey create(String label, int weight, int level, int concurrency) {
        String plaintext = generatePlaintext();
        ApiKey key = new ApiKey();
        key.setKeyHash(sha256(plaintext));
        // 同时存明文：后台需要随时复制 Key，只存哈希就无法回显
        key.setKeyValue(plaintext);
        key.setKeyPrefix(plaintext.substring(0, Math.min(11, plaintext.length())));
        key.setLabel(label);
        // 需求 8：Key 权重 0-9（0=无额外份额但仍可调度；停用由 enabled 独占）
        key.setWeight(UserAdminService.clampWeight(weight));
        key.setLevel(Math.max(0, level));
        key.setConcurrency(Math.max(1, concurrency));
        key.setEnabled(true);
        key.setCreatedAt(TimestampFill.nowString());
        key.setUpdatedAt(TimestampFill.nowString());
        ApiKey saved = key.save();
        log.info("[api-key] 新建 Key: id={}, label={}, weight={}, concurrency={}",
                saved != null ? saved.getId() : null, label, key.getWeight(), key.getConcurrency());
        return new CreatedKey(saved, plaintext);
    }

    /**
     * 新建 Key（带等级、会话并发上限与归属用户）。
     * <p>
     * 供审批通过路径使用：Key 在创建时即带上 owner_id，一次 save 落库，
     * 消除「先建 Key、再单独 patch owner_id」的两步窗口（中途崩溃会留下无主孤儿 Key）。
     *
     * @param label       名称
     * @param weight      权重
     * @param level       等级
     * @param concurrency 会话并发上限（&lt;1 会被纠正为 1）
     * @param ownerId     归属用户 id（用户门户「我的 Key」按此过滤），null 表示平台 Key
     * @return 新建结果
     */
    public CreatedKey create(String label, int weight, int level, int concurrency, Long ownerId) {
        return create(label, weight, level, concurrency, ownerId, 0, 0, 0);
    }

    /**
     * 新建 Key（带等级、会话并发上限、归属用户与配额/限速三阈值，功能二）。
     * <p>
     * 三阈值默认 0（不限）：旧调用方零改动；审批通过路径可显式设定
     * 日 token 配额（quotaTokens）、每分钟请求数上限（rpmLimit）与每分钟
     * token 数上限（tpmLimit）。限速检查在准入之后、转发之前执行
     * （{@code RateLimitService}），不占准入槽位。
     *
     * @param label       名称
     * @param weight      权重
     * @param level       等级
     * @param concurrency 会话并发上限（&lt;1 会被纠正为 1）
     * @param ownerId     归属用户 id（用户门户「我的 Key」按此过滤），null 表示平台 Key
     * @param quotaTokens 日 token 配额，0=不限（负值归一为 0）
     * @param rpmLimit    每分钟请求数上限，0=不限（负值归一为 0）
     * @param tpmLimit    每分钟 token 数上限，0=不限（负值归一为 0）
     * @return 新建结果
     */
    public CreatedKey create(String label, int weight, int level, int concurrency, Long ownerId,
                             int quotaTokens, int rpmLimit, int tpmLimit) {
        return create(label, weight, level, concurrency, ownerId, quotaTokens, rpmLimit, tpmLimit, null);
    }

    /**
     * 新建 Key（W199 增加最大上下文长度限制）。
     *
     * @param maxContextLength 该 Key 允许的最大上下文长度，null / &lt;=0 = 不限
     */
    public CreatedKey create(String label, int weight, int level, int concurrency, Long ownerId,
                             int quotaTokens, int rpmLimit, int tpmLimit, Integer maxContextLength) {
        String plaintext = generatePlaintext();
        ApiKey key = new ApiKey();
        key.setKeyHash(sha256(plaintext));
        key.setKeyValue(plaintext);
        key.setKeyPrefix(plaintext.substring(0, Math.min(11, plaintext.length())));
        key.setLabel(label);
        key.setWeight(UserAdminService.clampWeight(weight));
        key.setLevel(Math.max(0, level));
        key.setConcurrency(Math.max(1, concurrency));
        key.setOwnerId(ownerId);
        key.setQuotaTokens(Math.max(0, quotaTokens));
        key.setRpmLimit(Math.max(0, rpmLimit));
        key.setTpmLimit(Math.max(0, tpmLimit));
        key.setMaxContextLength(normalizeMaxContext(maxContextLength));
        key.setEnabled(true);
        key.setCreatedAt(TimestampFill.nowString());
        key.setUpdatedAt(TimestampFill.nowString());
        ApiKey saved = key.save();
        log.info("[api-key] 新建 Key: id={}, label={}, weight={}, concurrency={}, owner={}, quota={}, rpm={}, tpm={}",
                saved != null ? saved.getId() : null, label, key.getWeight(), key.getConcurrency(), ownerId,
                key.getQuotaTokens(), key.getRpmLimit(), key.getTpmLimit());
        return new CreatedKey(saved, plaintext);
    }

    /** 最大上下文长度归一：null / <=0 = 不限（null） */
    public static Integer normalizeMaxContext(Integer value) {
        return value == null || value <= 0 ? null : value;
    }

    /** 全部 Key（不含明文） */
    public List<ApiKey> list() {
        return ApiKey.all();
    }

    /**
     * 某用户名下的 Key（用户门户「我的 Key」）。
     * <p>
     * ownerId 为 null 时返回空列表（不返回全表）。
     */
    public List<ApiKey> listByOwner(Long ownerId) {
        if (ownerId == null) {
            return java.util.List.of();
        }
        return ApiKey.byOwner(ownerId);
    }

    /** 按主键取 */
    public ApiKey get(Long id) {
        return ApiKey.findById(id);
    }

    /**
     * 修改名称 / 权重 / 启用状态。
     * <p>
     * 每个参数传 {@code null} 表示「不修改」。这样界面上只改名称时不会误把权重清零。
     *
     * @param id      主键
     * @param label   名称，null=不改
     * @param weight  权重，null=不改；0-9 钳制（0=无额外份额但仍可调度，停用由 enabled 独占）
     * @param enabled 启用状态，null=不改
     * @return 更新后的实体，不存在返回 null
     */
    public ApiKey update(Long id, String label, Integer weight, Boolean enabled) {
        return update(id, label, weight, enabled, null);
    }

    /**
     * 修改名称 / 权重 / 启用状态 / 等级。
     *
     * @param level 等级，null=不改
     * @return 更新后的实体
     */
    public ApiKey update(Long id, String label, Integer weight, Boolean enabled, Integer level) {
        return update(id, label, weight, enabled, level, null);
    }

    /**
     * 修改名称 / 权重 / 启用状态 / 等级 / 会话并发上限。
     *
     * @param concurrency 会话并发上限，null=不改；&lt;1 会被纠正为 1
     * @return 更新后的实体
     */
    public ApiKey update(Long id, String label, Integer weight, Boolean enabled,
                         Integer level, Integer concurrency) {
        return update(id, label, weight, enabled, level, concurrency, null, null, null);
    }

    /**
     * 修改名称 / 权重 / 启用状态 / 等级 / 会话并发上限 / 配额与限速三阈值（功能二）。
     * <p>
     * 每个参数传 {@code null} 表示「不修改」：界面只改名称时不会误把配额清零。
     * 三阈值负值归一为 0（不限）。阈值变化后调度缓存立即失效——限速虽不在
     * 调度器缓存里，但保持与其余字段一致的失效语义，避免缓存与实体漂移。
     *
     * @param quotaTokens 日 token 配额，null=不改；0=不限
     * @param rpmLimit    每分钟请求数上限，null=不改；0=不限
     * @param tpmLimit    每分钟 token 数上限，null=不改；0=不限
     * @return 更新后的实体，不存在返回 null
     */
    public ApiKey update(Long id, String label, Integer weight, Boolean enabled,
                         Integer level, Integer concurrency,
                         Integer quotaTokens, Integer rpmLimit, Integer tpmLimit) {
        return update(id, label, weight, enabled, level, concurrency, quotaTokens, rpmLimit, tpmLimit, null);
    }

    /** 修改 Key（W199 增加最大上下文长度，null=不改） */
    public ApiKey update(Long id, String label, Integer weight, Boolean enabled,
                         Integer level, Integer concurrency,
                         Integer quotaTokens, Integer rpmLimit, Integer tpmLimit,
                         Integer maxContextLength) {
        ApiKey key = ApiKey.findById(id);
        if (key == null) {
            return null;
        }
        if (label != null) {
            // 允许把名称清空（用户主动清除），空串归一为 null
            key.setLabel(label.isBlank() ? null : label.trim());
        }
        if (weight != null) {
            // 需求 8：0-9 钳制；0 不再是停用（停用由 enabled 独占）
            key.setWeight(UserAdminService.clampWeight(weight));
        }
        if (enabled != null) {
            key.setEnabled(enabled);
        }
        if (level != null) {
            key.setLevel(Math.max(0, level));
        }
        if (concurrency != null) {
            key.setConcurrency(Math.max(1, concurrency));
        }
        if (quotaTokens != null) {
            key.setQuotaTokens(Math.max(0, quotaTokens));
        }
        if (rpmLimit != null) {
            key.setRpmLimit(Math.max(0, rpmLimit));
        }
        if (tpmLimit != null) {
            key.setTpmLimit(Math.max(0, tpmLimit));
        }
        if (maxContextLength != null) {
            key.setMaxContextLength(normalizeMaxContext(maxContextLength));
        }
        key.setUpdatedAt(TimestampFill.nowString());
        ApiKey saved = key.save();
        // 权重 / 启用状态 / 并发上限变了，调度器缓存的配置必须立刻失效
        configCache.invalidateWeights();
        log.info("[api-key] 更新 Key: id={}, label={}, weight={}, enabled={}, concurrency={}, quota={}, rpm={}, tpm={}",
                id, key.getLabel(), key.getWeight(), key.getEnabled(), key.getConcurrency(),
                key.getQuotaTokens(), key.getRpmLimit(), key.getTpmLimit());
        return saved;
    }

    /**
     * 重新生成 Key 明文（保留名称、权重、启用状态与主键）。
     * <p>
     * Key 泄露或丢失时原地换值：元数据保留，客户端只需更新一个字符串。
     * 换值后旧 Key 立即失效——鉴权按 {@code key_hash} 查询，哈希已改。
     *
     * @param id 主键
     * @return 新明文；Key 不存在返回 null
     */
    public String regenerate(Long id) {
        ApiKey key = ApiKey.findById(id);
        if (key == null) {
            return null;
        }
        String plaintext = generatePlaintext();
        key.setKeyHash(sha256(plaintext));
        key.setKeyValue(plaintext);
        key.setKeyPrefix(plaintext.substring(0, Math.min(11, plaintext.length())));
        key.setUpdatedAt(TimestampFill.nowString());
        key.save();
        configCache.invalidateWeights();
        log.info("[api-key] 重新生成 Key: id={}（旧值已立即失效）", id);
        return plaintext;
    }

    /** 启用 / 禁用 */
    public ApiKey setEnabled(Long id, boolean enabled) {
        return update(id, null, null, enabled);
    }

    /** 删除 Key（物理删除：Key 本身没有审计价值，删除即失效） */
    public boolean delete(Long id) {
        ApiKey key = ApiKey.findById(id);
        if (key == null) {
            return false;
        }
        ApiKey.self().newQuery().where("id", id).delete();
        configCache.invalidateWeights();
        log.info("[api-key] 删除 Key: id={}", id);
        return true;
    }

    /**
     * 按明文解析出可用 Key（准入鉴权用）。
     *
     * @param plaintext 请求 {@code Authorization} 中的 Key
     * @return 可用的 Key；不存在或被禁用返回 null
     */
    public ApiKey resolveUsable(String plaintext) {
        if (plaintext == null || plaintext.isBlank()) {
            return null;
        }
        ApiKey key = ApiKey.findByHash(sha256(plaintext.trim()));
        if (key == null || !key.isUsable()) {
            return null;
        }
        return key;
    }

    /** 记录最近使用时间（尽力而为，失败不影响准入） */
    public void touch(ApiKey key) {
        try {
            key.setLastUsedAt(TimestampFill.nowString());
            key.save();
        } catch (Exception e) {
            log.debug("[api-key] 更新 last_used_at 失败（忽略）: {}", e.getMessage());
        }
    }

    /** 生成 Key 明文：前缀 + 32 字节 URL-safe Base64 */
    private String generatePlaintext() {
        byte[] buf = new byte[32];
        RANDOM.nextBytes(buf);
        return KEY_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
    }

    /** SHA-256 十六进制 */
    public static String sha256(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 不支持 SHA-256", e);
        }
    }

    /**
     * 新建结果。
     *
     * @param key       已持久化的实体
     * @param plaintext Key 明文
     */
    public record CreatedKey(ApiKey key, String plaintext) {
    }
}
