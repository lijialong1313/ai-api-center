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
            --md-primary-container: #dee0ff;
            --md-on-primary-container: #00105c;
            --md-surface: #faf9fc;
            --md-on-surface: #1a1b20;
            --md-on-surface-variant: #45464f;
            --md-outline: #757680;
            --md-error-container: #ffdad6;
            --md-on-error-container: #410002;
            --md-warning-container: #fef3c7;
            --md-on-warning-container: #78350f;
            --md-radius-full: 999px;
            --md-radius-md: 12px;
        }
        * { box-sizing: border-box; }
        body {
            margin: 0; min-height: 100vh; display: flex; align-items: center; justify-content: center;
            font-family: "Roboto", "Noto Sans SC", "Microsoft YaHei", -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif;
            background: linear-gradient(135deg, #1a237e 0%, #283593 50%, #3949ab 100%);
            color: #e8eaf6; font-size: 14px; line-height: 1.55; padding: 20px;
        }
        .md-box {
            background: var(--md-surface); color: var(--md-on-surface);
            border-radius: 24px; padding: 40px 36px; width: 400px; max-width: 100%;
            box-shadow: 0 24px 60px rgba(0, 0, 0, 0.35); text-align: center;
        }
        .md-logo {
            width: 52px; height: 52px; border-radius: 14px; background: var(--md-primary);
            color: var(--md-on-primary); display: inline-flex; align-items: center; justify-content: center;
            font-size: 18px; font-weight: 700; margin-bottom: 16px;
        }
        .md-box h1 { font-size: 22px; font-weight: 600; margin: 0 0 6px; }
        .md-sub { color: var(--md-on-surface-variant); font-size: 13px; margin-bottom: 28px; }
        .md-btn {
            display: flex; width: 100%; align-items: center; justify-content: center; gap: 8px;
            height: 46px; border-radius: var(--md-radius-full); border: none;
            background: var(--md-primary); color: var(--md-on-primary);
            font: inherit; font-size: 15px; font-weight: 500; cursor: pointer; text-decoration: none;
            transition: background 0.15s;
        }
        .md-btn:hover { background: #3a4aa6; }
        .md-btn svg { width: 20px; height: 20px; fill: currentColor; }
        .md-alert {
            padding: 12px 16px; border-radius: var(--md-radius-md); margin-bottom: 20px; font-size: 13px;
            text-align: left; line-height: 1.55;
        }
        .md-alert--error { background: var(--md-error-container); color: var(--md-on-error-container); }
        .md-alert--warn { background: var(--md-warning-container); color: var(--md-on-warning-container); }
        .md-hint { margin-top: 24px; font-size: 12px; color: var(--md-on-surface-variant); line-height: 1.6; }
        .md-hint code {
            background: #eeedf4; padding: 1px 6px; border-radius: 6px;
            font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 11.5px;
        }
    </style>
</head>
<body>
<div class="md-box">
    <div class="md-logo">AI</div>
    <h1>{{ $title }}</h1>
    <div class="md-sub">AI API Center · vLLM 排队中间件</div>

    @if(isset($error) && $error != null)
    <div class="md-alert md-alert--error">{{ $error }}</div>
    @endif

    @if(isset($configured) && $configured)
    <a class="md-btn" href="/admin/login">
        <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12.65 10C11.83 7.67 9.61 6 7 6c-3.31 0-6 2.69-6 6s2.69 6 6 6c2.61 0 4.83-1.67 5.65-4H17v4h4v-4h2v-4H12.65zM7 14c-1.1 0-2-.9-2-2s.9-2 2-2 2 .9 2 2-.9 2-2 2z"/></svg>
        使用统一身份认证登录
    </a>
    <div class="md-hint">
        登录由学校统一身份认证系统完成，本系统不接触用户口令。
    </div>
    @else
    <div class="md-alert md-alert--warn">
        统一身份认证尚未配置，暂时无法登录。
    </div>
    <div class="md-hint">
        需要在配置中填写 <code>app.sso.client-id</code> 与
        <code>app.sso.client-secret</code>（由学校统一身份认证系统管理员分配），
        并确认 <code>app.sso.redirect-uri</code> 与认证系统登记的地址一致。
    </div>
    @endif
</div>
</body>
</html>