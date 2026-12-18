<!DOCTYPE html>
<html lang="zh-CN">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0">
    <title>{{ $title }} · AI API Center</title>
    <style>
        :root {
            --md-primary: #4355b9;
            --md-on-primary: #ffffff;
            --md-surface: #faf9fc;
            --md-surface-container: #eeedf4;
            --md-on-surface: #1a1b20;
            --md-on-surface-variant: #45464f;
            --md-error: #ba1a1a;
            --md-radius-full: 999px;
            --md-radius-md: 12px;
        }
        * { box-sizing: border-box; }
        body {
            margin: 0; min-height: 100vh; display: flex; align-items: center; justify-content: center;
            font-family: "Roboto", "Noto Sans SC", "Microsoft YaHei", -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif;
            background: #eeedf4; color: var(--md-on-surface); font-size: 14px; line-height: 1.55; padding: 20px;
        }
        .md-box {
            background: var(--md-surface); border-radius: 24px; padding: 44px 40px;
            width: 480px; max-width: 100%; text-align: center;
            box-shadow: 0 20px 50px rgba(16, 18, 28, 0.12);
        }
        .md-icon {
            width: 56px; height: 56px; border-radius: 50%; background: #ffdad6; color: var(--md-error);
            display: inline-flex; align-items: center; justify-content: center; margin-bottom: 18px;
        }
        .md-icon svg { width: 30px; height: 30px; fill: currentColor; }
        h1 { font-size: 21px; font-weight: 600; margin: 0 0 12px; color: var(--md-error); }
        .md-box p { color: var(--md-on-surface-variant); margin: 0 0 8px; }
        .md-who {
            margin: 18px 0; padding: 14px; background: var(--md-surface-container);
            border-radius: var(--md-radius-md); text-align: left; font-size: 13.5px; line-height: 1.7;
        }
        .md-who strong { font-weight: 600; }
        .md-who .muted { color: var(--md-on-surface-variant); }
        .md-btn {
            display: inline-flex; align-items: center; justify-content: center; gap: 8px;
            margin-top: 18px; height: 42px; padding: 0 24px; border-radius: var(--md-radius-full);
            background: var(--md-primary); color: var(--md-on-primary); text-decoration: none;
            font-size: 14px; font-weight: 500; transition: background 0.15s;
        }
        .md-btn:hover { background: #3a4aa6; }
        .md-btn svg { width: 18px; height: 18px; fill: currentColor; }
    </style>
</head>
<body>
<div class="md-box">
    <div class="md-icon">
        <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm1 15h-2v-2h2v2zm0-4h-2V7h2v6z"/></svg>
    </div>
    <h1>无访问权限</h1>
    <p>当前账号可以通过统一身份认证登录，但没有管理后台权限。</p>
    @if(isset($user) && $user != null)
    <div class="md-who">
        <strong>{{ $user->getName() }}</strong>（{{ $user->getStaffNo() }}）<br>
        <span class="muted">部门：{{ $user->getCollege() }}</span><br>
        <span class="muted">角色：{{ $user->getAllRoles() }}</span>
    </div>
    @endif
    <p style="font-size: 13px;">管理后台仅对具备教师 / 管理员角色的账号开放。如需使用，请联系系统管理员为你授权。</p>
    <a class="md-btn" href="/portal">
        <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M19 3H5c-1.1 0-2 .9-2 2v14c0 1.1.9 2 2 2h14c1.1 0 2-.9 2-2V5c0-1.1-.9-2-2-2zm-5 14H7v-2h7v2zm3-4H7v-2h10v2zm0-4H7V7h10v2z"/></svg>
        前往用户门户（申请使用模型）
    </a>
    <a class="md-btn md-btn--ghost" href="/admin/logout" style="margin-left:10px;background:transparent;color:var(--md-on-surface-variant);border:1px solid var(--md-outline-variant)">
        <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M17 7l-1.41 1.41L18.17 11H8v2h10.17l-2.58 2.58L17 17l5-5zM4 5h8V3H4c-1.1 0-2 .9-2 2v14c0 1.1.9 2 2 2h8v-2H4V5z"/></svg>
        退出登录
    </a>
</div>
</body>
</html>