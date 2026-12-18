package com.weacsoft.aiApiCenter.app.service;

import com.weacsoft.aiApiCenter.app.model.AdminUser;
import com.weacsoft.jaravel.vendor.database.TimestampFill;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 管理员账号管理。
 * <p>
 * 管理员账号通常在首次统一身份认证登录时自动开通（见 {@link UserProvisionService}）。
 * 本服务用于预先授权与人工调整：
 * <ul>
 *   <li>某人尚未登录过，先按学工号建立管理员记录，其首次登录即生效；</li>
 *   <li>某人已登录但角色未命中 {@code app.sso.admin-roles}，需要单独提权；</li>
 *   <li>离职或转岗时立即停用。</li>
 * </ul>
 * 提权只能通过本服务把 {@code role} 置为 {@code admin} 完成。
 */
@Service
public class AdminUserService {

    private static final Logger log = LoggerFactory.getLogger(AdminUserService.class);

    /** 守卫锁：把「最后管理员守卫检查 → 写入」整体串行化，消除 check-then-write 竞态 */
    private static final Object GUARD_LOCK = new Object();

    /** 角色：管理员 */
    public static final String ROLE_ADMIN = "admin";

    /** 角色：普通用户（可登录，但进不了后台） */
    public static final String ROLE_USER = "user";

    /** 全部账号（管理界面列表用） */
    public List<AdminUser> list() {
        return AdminUser.all();
    }

    /** 按主键取 */
    public AdminUser get(Long id) {
        return AdminUser.findById(id);
    }

    /**
     * 新建管理员账号（预先授权）。
     * <p>
     * 只需要学工号：其余信息（姓名、部门、角色）会在该用户第一次 SSO 登录时
     * 由 {@link UserProvisionService} 自动补齐并覆盖。
     *
     * @param staffNo 学工号（唯一）
     * @param name    姓名，可空
     * @param role    {@code admin} / {@code user}，非法值按 user 处理
     * @return 新建的账号；学工号已存在时返回 null
     */
    public synchronized AdminUser create(String staffNo, String name, String role) {
        if (staffNo == null || staffNo.isBlank()) {
            return null;
        }
        String normalized = staffNo.trim();
        if (AdminUser.findByStaffNo(normalized) != null) {
            log.warn("[admin-user] 学工号已存在，拒绝重复创建: {}", normalized);
            return null;
        }
        // staff_no 有唯一约束且 BaseModel 软删除：被删除账号的行仍占用唯一索引。
        // 预先授权 / SSO  provisioning 重建同名工号时，复用并恢复旧行而不是新插
        // （否则撞 SQLITE_CONSTRAINT_UNIQUE）。
        gaarason.database.contract.eloquent.Record<AdminUser, Long> trashedRecord =
                AdminUser.self().onlyTrashed().where("staff_no", normalized).first();
        if (trashedRecord != null) {
            AdminUser revived = trashedRecord.toObject();
            AdminUser.self().withTrashed().where("id", revived.getId()).restore();
            revived.setName(name == null || name.isBlank() ? normalized : name.trim());
            revived.setRole(normalizeRole(role));
            revived.setRoleName(revived.getRole());
            revived.setAllRoles(revived.getRole());
            revived.setEnabled(true);
            revived.setUpdatedAt(TimestampFill.nowString());
            AdminUser saved = revived.save();
            log.info("[admin-user] 恢复已删除账号并重新授权: staffNo={}, role={}",
                    normalized, saved.getRole());
            return saved;
        }

        AdminUser user = new AdminUser();
        user.setStaffNo(normalized);
        user.setName(name == null || name.isBlank() ? normalized : name.trim());
        user.setRole(normalizeRole(role));
        user.setRoleName(user.getRole());
        user.setAllRoles(user.getRole());
        user.setEnabled(true);
        user.setCreatedAt(TimestampFill.nowString());
        user.setUpdatedAt(TimestampFill.nowString());
        AdminUser saved = user.save();
        log.info("[admin-user] 新建账号: staffNo={}, role={}", normalized, user.getRole());
        return saved;
    }

    /**
     * 修改账号的角色与启用状态。
     * <p>
     * 只更新传入的非空字段。角色切换会同步 {@code roleName / allRoles}，
     * 保持界面显示与权限一致。
     *
     * @param id      主键
     * @param role    新角色，null 表示不改
     * @param enabled 新启用状态，null 表示不改
     * @return 更新后的账号；不存在返回 null
     */
    public AdminUser update(Long id, String role, Boolean enabled) {
        return update(id, null, role, enabled);
    }

    /**
     * 修改姓名 / 角色 / 启用状态。每个参数 {@code null} 表示不修改。
     * <p>
     * 姓名与部门在该用户下次统一身份认证登录时会被认证系统返回的值覆盖
     * （组织信息以认证系统为准）。
     * <p>
     * <b>不带最后管理员守卫</b>：面向批量运维脚本（可停用任意账号）。
     * 后台 HTTP 写路径必须走 {@link #updateGuarded}，守卫在控制器层统一生效。
     *
     * @param id      主键
     * @param name    姓名，null=不改
     * @param role    角色，null=不改
     * @param enabled 启用状态，null=不改
     * @return 更新后的账号
     */
    public AdminUser update(Long id, String name, String role, Boolean enabled) {
        AdminUser user = AdminUser.findById(id);
        if (user == null) {
            return null;
        }
        if (name != null) {
            user.setName(name.isBlank() ? null : name.trim());
        }
        if (role != null && !role.isBlank()) {
            String normalized = normalizeRole(role);
            user.setRole(normalized);
            user.setRoleName(normalized);
            user.setAllRoles(normalized);
        }
        if (enabled != null) {
            user.setEnabled(enabled);
        }
        user.setUpdatedAt(TimestampFill.nowString());
        AdminUser saved = user.save();
        log.info("[admin-user] 更新账号: id={}, role={}, enabled={}", id, user.getRole(), user.getEnabled());
        return saved;
    }

    /**
     * 带最后管理员守卫的更新：若本次变更会使「最后一个可用管理员」失去管理员身份
     * 或被停用，则拒绝并返回 {@code null}（与 {@link #delete} 的守卫口径一致）。
     * <p>
     * 认证开启后若把唯一管理员降权或停用，将无人能进入管理后台（RequireAdmin 拦下所有人），
     * 只能改库恢复——守卫在写入前拦截这一不可逆状态。
     *
     * @return 更新后的账号；账号不存在或命中最后管理员守卫返回 {@code null}
     */
    public AdminUser updateGuarded(Long id, String name, String role, Boolean enabled) {
        // 守卫检查与写入必须在同一把锁内完成：否则两个并发请求（如同时降权+停用最后管理员）
        // 都能通过 wouldRemoveLastAdmin 检查，导致系统零管理员、无法再登录后台。
        synchronized (GUARD_LOCK) {
            AdminUser user = AdminUser.findById(id);
            if (user == null) {
                return null;
            }
            if (wouldRemoveLastAdmin(user, role, enabled)) {
                log.warn("[admin-user] 拒绝把最后一个可用管理员降权/停用: id={}, staffNo={}", id, user.getStaffNo());
                return null;
            }
            return update(id, name, role, enabled);
        }
    }

    /**
     * 判断「把该账号改成 role/enabled 后」是否会移除最后一个可用管理员。
     * 仅当它当前是可用管理员（isAdmin 且启用），且变更后不再满足，且全库仅此一个可用管理员时成立。
     */
    private boolean wouldRemoveLastAdmin(AdminUser user, String role, Boolean enabled) {
        if (!user.isAdmin() || !Boolean.TRUE.equals(user.getEnabled())) {
            return false;
        }
        boolean willBeAdmin = (role != null && !role.isBlank())
                ? ROLE_ADMIN.equals(normalizeRole(role))
                : true;
        boolean willBeEnabled = enabled != null ? enabled : true;
        if (willBeAdmin && willBeEnabled) {
            return false;   // 仍是可用管理员，无风险
        }
        // 它将不再是可用管理员：数一下全库可用管理员是否只有它一个
        long activeAdmins = AdminUser.all().stream().filter(AdminUser::isAdmin).count();
        return activeAdmins <= 1;
    }

    /**
     * 启用 / 停用。
     * <p>
     * 不做「最后管理员」守卫（守卫统一放在控制器层，见 {@link #updateGuarded}），
     * 以便批量运维脚本可以停用任意账号。
     *
     * @return 更新后的账号；账号不存在返回 {@code null}
     */
    public AdminUser setEnabled(Long id, boolean enabled) {
        return update(id, null, enabled);
    }

    /**
     * 切换 admin / user。
     * <p>
     * 与 {@link #setEnabled} 同样<b>不带守卫</b>（守卫统一在控制器层走
     * {@link #updateGuarded}）。后台 HTTP 路径请使用带守卫的 updateGuarded。
     *
     * @return 切换后的账号；账号不存在返回 {@code null}
     */
    public AdminUser toggleRole(Long id) {
        AdminUser user = AdminUser.findById(id);
        if (user == null) {
            return null;
        }
        String next = ROLE_ADMIN.equalsIgnoreCase(user.getRole()) ? ROLE_USER : ROLE_ADMIN;
        return update(id, null, next, null);
    }

    /**
     * 删除账号。最后一个可用管理员不允许删除。
     *
     * @param id 主键
     * @return 删除成功返回 true；不存在或是最后一个可用管理员返回 false
     */
    public boolean delete(Long id) {
        synchronized (GUARD_LOCK) {
            AdminUser user = AdminUser.findById(id);
            if (user == null) {
                return false;
            }
            if (isLastActiveAdmin(user)) {
                log.warn("[admin-user] 拒绝删除最后一个可用管理员: id={}, staffNo={}", id, user.getStaffNo());
                return false;
            }
            AdminUser.self().newQuery().where("id", id).delete();
            log.info("[admin-user] 删除账号: id={}, staffNo={}", id, user.getStaffNo());
            return true;
        }
    }

    /**
     * 判断该账号是否是最后一个可用的管理员。
     * 已停用或非 admin 角色的账号不计入。
     *
     * @param user 待删账号
     * @return 是最后一个返回 true
     */
    private boolean isLastActiveAdmin(AdminUser user) {
        if (!user.isAdmin()) {
            return false;
        }
        long activeAdmins = AdminUser.all().stream().filter(AdminUser::isAdmin).count();
        return activeAdmins <= 1;
    }

    /** 统计：管理员数 / 总数（控制台用） */
    public long countAdmins() {
        return AdminUser.all().stream().filter(AdminUser::isAdmin).count();
    }

    /**
     * 归一化角色值。
     *
     * @param role 输入
     * @return {@code admin} 或 {@code user}
     */
    private static String normalizeRole(String role) {
        if (role == null) {
            return ROLE_USER;
        }
        String trimmed = role.trim();
        return ROLE_ADMIN.equalsIgnoreCase(trimmed) ? ROLE_ADMIN : ROLE_USER;
    }
}
