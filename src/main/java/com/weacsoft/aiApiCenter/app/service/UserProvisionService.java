package com.weacsoft.aiApiCenter.app.service;

import com.weacsoft.aiApiCenter.app.model.AdminUser;
import com.weacsoft.jaravel.vendor.database.TimestampFill;
import com.weacsoft.aiApiCenter.config.SsoProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 统一身份认证用户 → 本地管理员账号的开通与同步。
 * <p>
 * 首次登录时创建 {@code admin_users} 记录，之后每次登录刷新姓名 / 部门 / 角色
 * （组织信息以认证系统为准，本地缓存需随之更新）。
 * <p>
 * 管理员判定：{@code allRole} 命中 {@code app.sso.admin-roles} 中任一角色即为管理员。
 * 认证通过不等于授予管理权限。
 */
@Service
public class UserProvisionService {

    private static final Logger log = LoggerFactory.getLogger(UserProvisionService.class);

    private final SsoProperties ssoProperties;

    public UserProvisionService(SsoProperties ssoProperties) {
        this.ssoProperties = ssoProperties;
    }

    /**
     * 按统一身份认证返回的身份开通 / 更新本地账号。
     * <p>
     * 方法级 synchronized：JVM 内闭合「查后插」竞态（同一学工号并发首次登录不会建出两条记录）。
     * 不依赖数据库唯一索引（jaravel-vendor 的 Schema API 无建唯一索引能力，且既有重复行会让
     * 建索引失败阻断启动），单实例部署下 synchronized 已足够。
     * <p>
     * 同步规则：
     * <ul>
     *   <li>姓名 / 部门 / 角色列表以认证系统为准，每次登录刷新；但 allRoles 缺失（null）时
     *       <b>保留本地已存值</b>，避免 IdP 未返回角色列表时把本地数据清成 null；</li>
     *   <li>命中管理员角色且本地已是 admin 之外的角色 → 自动提权（覆盖后台人工调低的旧值）；</li>
     *   <li>不自动降级（本地 admin 不因角色列表未命中被降权），不自动重新启用停用账号。</li>
     * </ul>
     *
     * @param ssoUser 认证系统返回的用户身份
     * @return 本地账号（已持久化）
     */
    public synchronized AdminUser provision(SsoService.SsoUser ssoUser) {
        AdminUser existing = AdminUser.findByStaffNo(ssoUser.staffNo());
        boolean isAdmin = matchesAdminRole(ssoUser);

        AdminUser user = existing != null ? existing : new AdminUser();
        user.setStaffNo(ssoUser.staffNo());
        user.setName(ssoUser.name());
        user.setCollege(ssoUser.college());
        user.setRoleName(ssoUser.roleName());
        // allRoles 缺失时不覆盖本地已存值（IdP 未返回角色列表 ≠ 角色被清空）
        if (ssoUser.allRoles() != null) {
            user.setAllRoles(String.join(",", ssoUser.allRoles()));
        }
        user.setLastLoginAt(TimestampFill.nowString());
        if (existing == null) {
            user.setRole(isAdmin ? "admin" : "user");
            user.setEnabled(true);
            user.setCreatedAt(TimestampFill.nowString());
        } else if (isAdmin && !AdminUserService.ROLE_ADMIN.equals(user.getRole())) {
            // 命中管理员角色但本地角色未同步（如后台曾人工降权、或角色配置后来才加上）→ 自动提权
            log.info("[sso] 账号自动提权: staffNo={}, 旧角色={} -> admin", ssoUser.staffNo(), user.getRole());
            user.setRole(AdminUserService.ROLE_ADMIN);
        }
        user.setUpdatedAt(TimestampFill.nowString());

        AdminUser saved = user.save();
        log.info("[sso] 账号同步完成: staffNo={}, name={}, 管理员={}, 新建={}",
                ssoUser.staffNo(), ssoUser.name(), saved != null && saved.isAdmin(), existing == null);
        return saved != null ? saved : user;
    }

    /**
     * 是否为管理员：{@code allRole} 命中配置的管理员角色。
     * <p>
     * 已是 {@code admin} 的账号不会因本次角色列表未命中而被降级；降级需在后台人工调整。
     */
    public boolean matchesAdminRole(SsoService.SsoUser ssoUser) {
        List<String> roles = ssoUser.allRoles();
        if (roles == null || roles.isEmpty()) {
            return false;
        }
        String configured = ssoProperties.getAdminRoles();
        if (configured == null || configured.isBlank()) {
            return false;
        }
        for (String allowed : configured.split(",")) {
            String target = allowed.trim();
            if (target.isEmpty()) {
                continue;
            }
            for (String role : roles) {
                if (role != null && role.trim().equals(target)) {
                    return true;
                }
            }
        }
        return false;
    }
}
