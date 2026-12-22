package com.weacsoft.aiApiCenter.app.service;

import com.weacsoft.jaravel.vendor.database.TimestampFill;
import com.weacsoft.aiApiCenter.app.model.AccessRequest;
import com.weacsoft.aiApiCenter.app.model.ApiKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;

/**
 * 访问申请审批服务（需求 2/5）。
 * <p>
 * 复用 admin_users（不建新用户表）：SSO 首登已由 UserProvisionService 自动开通 role=user。
 * 流程：用户提交（选模型 + 填用途）→ 管理员批准 → 自动生成 API Key 挂 owner_id →
 * 用户门户可见自己的 Key 与用途；驳回留 reviewNote。
 */
@Service
public class AccessRequestService {

    private static final Logger log = LoggerFactory.getLogger(AccessRequestService.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final ApiKeyService apiKeyService;

    public AccessRequestService(ApiKeyService apiKeyService) {
        this.apiKeyService = apiKeyService;
    }

    /** 用户提交申请（同一用户同一模型只允许一条待审批，防重复提交） */
    public synchronized AccessRequest submit(Long userId, String model, String purpose) {
        if (userId == null || model == null || model.isBlank()) {
            throw new IllegalArgumentException("user_id 与 model 必填");
        }
        List<AccessRequest> dup = AccessRequest.byUser(userId).stream()
                .filter(r -> AccessRequest.STATUS_PENDING.equals(r.getStatus())
                        && model.equals(r.getModel()))
                .toList();
        if (!dup.isEmpty()) {
            throw new IllegalStateException("你已提交过该模型的申请，正在等待审批");
        }
        AccessRequest req = new AccessRequest();
        req.setUserId(userId);
        req.setModel(model.trim());
        req.setPurpose(purpose == null ? "" : purpose.trim());
        req.setStatus(AccessRequest.STATUS_PENDING);
        req.setCreatedAt(TimestampFill.nowString());
        AccessRequest saved = req.save();
        log.info("[access-request] 用户 {} 提交申请: model={}", userId, model);
        return saved;
    }

    /**
     * 管理员批准：生成 API Key（weight=1, level=0, concurrency=1, owner=申请人）并挂到申请单。
     *
     * @return 新建的明文 Key；申请单不存在或已处理返回 null
     */
    public synchronized String approve(Long requestId, Long reviewerId, String reviewNote) {
        AccessRequest req = AccessRequest.findById(requestId);
        if (req == null || !AccessRequest.STATUS_PENDING.equals(req.getStatus())) {
            return null;
        }
        // 一次 create 即带 owner_id（单条 save 落库），消除「先建 Key 再 patch owner」
        // 的孤儿窗口——中途崩溃不会再留下无主 Key。
        // label 截到列宽（api_keys.label string(128)）：model 来自用户自由输入，
        // 超长会撞 SQLite 约束 / MySQL 严格模式报错。
        String label = "user-" + req.getUserId() + "-" + req.getModel();
        if (label.length() > 128) {
            label = label.substring(0, 128);
        }
        ApiKeyService.CreatedKey created = apiKeyService.create(label, 1, 0, 1, req.getUserId());
        ApiKey key = created.key();
        req.setStatus(AccessRequest.STATUS_APPROVED);
        req.setApiKeyId(key != null ? key.getId() : null);
        req.setReviewedBy(reviewerId);
        req.setReviewedAt(TimestampFill.nowString());
        req.setReviewNote(reviewNote);
        req.save();
        log.info("[access-request] 申请 {} 已批准: reviewer={} keyId={}",
                requestId, reviewerId, key != null ? key.getId() : null);
        return created.plaintext();
    }

    /** 管理员驳回：留 reviewNote */
    public synchronized boolean reject(Long requestId, Long reviewerId, String reviewNote) {
        AccessRequest req = AccessRequest.findById(requestId);
        if (req == null || !AccessRequest.STATUS_PENDING.equals(req.getStatus())) {
            return false;
        }
        req.setStatus(AccessRequest.STATUS_REJECTED);
        req.setReviewedBy(reviewerId);
        req.setReviewedAt(TimestampFill.nowString());
        req.setReviewNote(reviewNote);
        req.save();
        log.info("[access-request] 申请 {} 已驳回: reviewer={} note={}",
                requestId, reviewerId, reviewNote);
        return true;
    }

    /** 全部申请（管理员列表） */
    public List<AccessRequest> listAll() {
        return AccessRequest.all();
    }

    /** 待审批队列 */
    public List<AccessRequest> listPending() {
        return AccessRequest.pending();
    }

    /** 某用户的申请（用户门户「我的申请」） */
    public List<AccessRequest> listByUser(Long userId) {
        return AccessRequest.byUser(userId);
    }

    /**
     * 可选模型列表：模型注册表（enabled=true）优先，后端池 default_model 补充。
     * <p>
     * 注册表为空时回退到后端池聚合（向后兼容：管理员还没建模型注册表也能用）。
     */
    public List<String> availableModels() {
        java.util.LinkedHashSet<String> result = new java.util.LinkedHashSet<>();
        // 优先：模型注册表中 enabled 的模型
        for (com.weacsoft.aiApiCenter.app.model.AiModel m : com.weacsoft.aiApiCenter.app.model.AiModel.enabled()) {
            if (m.getModelName() != null && !m.getModelName().isBlank()) {
                result.add(m.getModelName());
            }
        }
        // 补充：后端池的 default_model（注册表为空时这是唯一来源）
        for (com.weacsoft.aiApiCenter.app.model.BackendPool pool : com.weacsoft.aiApiCenter.app.model.BackendPool.schedulable()) {
            String dm = pool.getDefaultModel();
            if (dm != null && !dm.isBlank()) {
                result.add(dm);
            }
        }
        return List.copyOf(result);
    }
}