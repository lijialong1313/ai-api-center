package com.weacsoft.aiApiCenter.app.model;

import com.weacsoft.jaravel.vendor.database.BaseModel;
import com.weacsoft.jaravel.vendor.database.TimestampFill;
import gaarason.database.annotation.Column;
import gaarason.database.annotation.Primary;
import gaarason.database.annotation.Table;
import gaarason.database.appointment.OrderBy;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * 访问申请（需求 2/5）：普通用户提交「选模型 + 填用途」，管理员审批。
 * <p>
 * 批准时生成 API Key 挂到 {@code apiKeyId}；驳回留 {@code reviewNote}。
 * status：PENDING / APPROVED / REJECTED。
 */
@Repository
@Table(name = "access_requests")
public class AccessRequest extends BaseModel<AccessRequest, Long> {

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_APPROVED = "APPROVED";
    public static final String STATUS_REJECTED = "REJECTED";

    @Primary
    @Column(name = "id")
    private Long id;

    /** 申请人（admin_users.id） */
    @Column(name = "user_id")
    private Long userId;

    /** 申请使用的模型名（只允许选模型） */
    @Column(name = "model")
    private String model;

    /** 用途说明 */
    @Column(name = "purpose")
    private String purpose;

    /** PENDING / APPROVED / REJECTED */
    @Column(name = "status")
    private String status;

    /** 批准后生成的 API Key 主键 */
    @Column(name = "api_key_id")
    private Long apiKeyId;

    /** 审批人（admin_users.id） */
    @Column(name = "reviewed_by")
    private Long reviewedBy;

    @Column(name = "reviewed_at")
    private String reviewedAt;

    @Column(name = "review_note")
    private String reviewNote;

    @Column(name = "created_at", fill = TimestampFill.CreatedTimeStringFill.class)
    private String createdAt;

    @Column(name = "updated_at", fill = TimestampFill.UpdatedTimeStringFill.class)
    private String updatedAt;

    public static AccessRequest self() {
        return BaseModel.self(AccessRequest.class);
    }

    public static AccessRequest findById(Long id) {
        if (id == null) {
            return null;
        }
        gaarason.database.contract.eloquent.Record<AccessRequest, Long> record =
                AccessRequest.self().find(id);
        return record == null ? null : record.toObject();
    }

    public static List<AccessRequest> all() {
        return AccessRequest.self().newQuery()
                .orderBy("id", OrderBy.DESC)
                .get()
                .toObjectList();
    }

    /** 全部待审批申请 */
    public static List<AccessRequest> pending() {
        return AccessRequest.self().newQuery()
                .where("status", STATUS_PENDING)
                .orderBy("id", OrderBy.ASC)
                .get()
                .toObjectList();
    }

    /** 某用户的全部申请 */
    public static List<AccessRequest> byUser(Long userId) {
        if (userId == null) {
            return List.of();
        }
        return AccessRequest.self().newQuery()
                .where("user_id", userId)
                .orderBy("id", OrderBy.DESC)
                .get()
                .toObjectList();
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getUserId() { return userId; }
    public void setUserId(Long userId) { this.userId = userId; }
    public String getModel() { return model; }
    public void setModel(String model) { this.model = model; }
    public String getPurpose() { return purpose; }
    public void setPurpose(String purpose) { this.purpose = purpose; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public Long getApiKeyId() { return apiKeyId; }
    public void setApiKeyId(Long apiKeyId) { this.apiKeyId = apiKeyId; }
    public Long getReviewedBy() { return reviewedBy; }
    public void setReviewedBy(Long reviewedBy) { this.reviewedBy = reviewedBy; }
    public String getReviewedAt() { return reviewedAt; }
    public void setReviewedAt(String reviewedAt) { this.reviewedAt = reviewedAt; }
    public String getReviewNote() { return reviewNote; }
    public void setReviewNote(String reviewNote) { this.reviewNote = reviewNote; }
    public String getCreatedAt() { return createdAt; }
    public void setCreatedAt(String createdAt) { this.createdAt = createdAt; }
    public String getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(String updatedAt) { this.updatedAt = updatedAt; }

    public boolean isPending() {
        return STATUS_PENDING.equals(status);
    }

    @Override
    public String toString() {
        return "AccessRequest{id=" + id + ", userId=" + userId + ", model='" + model
                + "', status='" + status + "'}";
    }
}