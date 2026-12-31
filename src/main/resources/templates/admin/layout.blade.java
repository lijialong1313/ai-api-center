<!DOCTYPE html>
<html lang="zh-CN">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0">
    <title>@yield('title', '管理后台') · AI API Center</title>
    <!-- MDUI 2 组件库（离线内联，无外部依赖；全局组件 + 主题令牌 + 图标） -->
    <link rel="stylesheet" href="/mdui/mdui.css">
    <script src="/mdui/mdui.global.js"></script>
    <style>
        /* ============ 设计系统：MDUI 2 主题令牌（离线内联，与 MDUI 2 官方令牌同值） ============ */
        :root {
            --md-primary: #4355b9;
            --md-primary-hover: #3a4aa6;
            --md-on-primary: #ffffff;
            --md-primary-container: #dee0ff;
            --md-primary-container-hover: #d3d6f8;
            --md-on-primary-container: #00105c;
            --md-primary-alpha: rgba(67, 85, 185, 0.08);

            --md-surface: #faf9fc;
            --md-surface-container-low: #f4f3f9;
            --md-surface-container: #eeedf4;
            --md-surface-container-high: #e8e7ee;

            --md-on-surface: #1a1b20;
            --md-on-surface-variant: #45464f;
            --md-outline: #757680;
            --md-outline-variant: #c9c9d3;

            --md-error: #ba1a1a;
            --md-error-hover: #a01818;
            --md-on-error: #ffffff;
            --md-error-container: #ffdad6;
            --md-on-error-container: #410002;

            --md-success: #15803d;
            --md-success-container: #dcfce7;
            --md-on-success-container: #14532d;
            --md-warning: #b45309;
            --md-warning-container: #fef3c7;
            --md-on-warning-container: #78350f;

            --md-radius-sm: 8px;
            --md-radius-md: 12px;
            --md-radius-lg: 16px;
            --md-radius-full: 999px;
            --md-shadow-1: 0 1px 2px rgba(16, 18, 28, 0.10), 0 1px 3px 1px rgba(16, 18, 28, 0.06);
            --md-shadow-2: 0 4px 8px 3px rgba(16, 18, 28, 0.10), 0 1px 3px rgba(16, 18, 28, 0.12);
        }
        * { box-sizing: border-box; }
        body {
            margin: 0;
            font-family: "Roboto", "Noto Sans SC", "Microsoft YaHei", -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif;
            background: var(--md-surface-container-low);
            color: var(--md-on-surface);
            font-size: 14px;
            line-height: 1.55;
            -webkit-font-smoothing: antialiased;
        }
        .mono { font-family: ui-monospace, SFMono-Regular, Consolas, "Courier New", monospace; font-size: 12.5px; }
        .muted { color: var(--md-on-surface-variant); }

        /* ---------- 外壳与导航抽屉（MDUI 2 mdui-layout / navigation-drawer 骨架） ---------- */
        .md-shell { display: flex; min-height: 100vh; }
        .md-drawer {
            width: 256px; flex-shrink: 0; background: var(--md-surface);
            position: sticky; top: 0; height: 100vh; overflow-y: auto;
            display: flex; flex-direction: column;
        }
        .md-drawer-brand { display: flex; align-items: center; gap: 12px; padding: 20px 18px 16px; }
        .md-logo {
            width: 38px; height: 38px; border-radius: 10px; background: var(--md-primary);
            color: var(--md-on-primary); display: flex; align-items: center; justify-content: center;
            font-size: 14px; font-weight: 700; letter-spacing: 0.5px; flex-shrink: 0;
        }
        .md-brand-text { font-size: 15px; font-weight: 600; line-height: 1.25; }
        .md-brand-text small { display: block; font-weight: 400; font-size: 11px; color: var(--md-on-surface-variant); }
        .md-nav { padding: 6px 10px; display: flex; flex-direction: column; gap: 2px; flex: 1; }
        .md-nav-item {
            display: flex; align-items: center; gap: 12px; height: 50px; padding: 0 18px;
            border-radius: var(--md-radius-full); color: var(--md-on-surface-variant);
            text-decoration: none; font-weight: 500; font-size: 13.5px;
            transition: background 0.15s, color 0.15s;
        }
        .md-nav-item svg { width: 21px; height: 21px; fill: currentColor; flex-shrink: 0; }
        .md-nav-item:hover { background: var(--md-surface-container); }
        .md-nav-item--active { background: var(--md-primary-container); color: var(--md-on-primary-container); }
        /* W247：导航图标用内联 SVG（mdui-list-item 的 icon="xxx" 属性依赖 Material Icons 字体，
           离线包没带字体文件，图标名会 fallback 成可见文字「dashboard」等） */
        .md-nav-ico { display: inline-flex; align-items: center; justify-content: center; width: 24px; height: 24px; }
        .md-nav-ico svg { width: 22px; height: 22px; fill: currentColor; }
        .md-drawer-foot { padding: 14px; }
        .md-foot-card {
            background: var(--md-surface-container-low); border-radius: var(--md-radius-md);
            padding: 12px 14px;
        }
        .md-foot-title { font-size: 12px; font-weight: 600; margin-bottom: 4px; }
        .md-foot-sub { font-size: 11.5px; color: var(--md-on-surface-variant); line-height: 1.5; }
        .md-scrim { display: none; }

        /* ---------- 主区与顶栏 ---------- */
        .md-main { flex: 1; min-width: 0; display: flex; flex-direction: column; }
        .md-topbar {
            position: sticky; top: 0; z-index: 20; display: flex; align-items: center; gap: 10px;
            height: 64px; padding: 0 20px; background: var(--md-surface);
            border-bottom: 1px solid var(--md-outline-variant);
        }
        .md-topbar-title { font-size: 19px; font-weight: 600; margin: 0; flex: 1; min-width: 0; }
        .md-topbar-right { display: flex; align-items: center; gap: 8px; }
        .md-userchip {
            display: flex; align-items: center; gap: 10px; padding: 4px 14px 4px 4px;
            border-radius: var(--md-radius-full); background: var(--md-surface-container);
        }
        .md-avatar {
            width: 34px; height: 34px; border-radius: 50%; background: var(--md-primary-container);
            color: var(--md-on-primary-container); display: flex; align-items: center; justify-content: center;
            flex-shrink: 0;
        }
        .md-avatar svg { width: 20px; height: 20px; fill: currentColor; }
        .md-userchip-name { font-size: 13px; font-weight: 600; line-height: 1.25; }
        .md-userchip-sub { font-size: 11px; color: var(--md-on-surface-variant); line-height: 1.25; }

        .md-content { padding: 24px 26px 48px; flex: 1; }

        /* ---------- 按钮 ---------- */
        button { font-family: inherit; }
        .md-btn {
            display: inline-flex; align-items: center; justify-content: center; gap: 8px;
            height: 40px; padding: 0 22px; border-radius: var(--md-radius-full); border: none;
            background: var(--md-primary); color: var(--md-on-primary);
            font: inherit; font-size: 14px; font-weight: 500; cursor: pointer;
            text-decoration: none; white-space: nowrap;
            transition: background 0.15s, box-shadow 0.15s;
        }
        .md-btn:hover { background: var(--md-primary-hover); }
        .md-btn svg { width: 18px; height: 18px; fill: currentColor; }
        .md-btn--tonal { background: var(--md-primary-container); color: var(--md-on-primary-container); }
        .md-btn--tonal:hover { background: var(--md-primary-container-hover); }
        .md-btn--outlined {
            background: transparent; border: 1px solid var(--md-outline); color: var(--md-primary);
        }
        .md-btn--outlined:hover { background: var(--md-primary-alpha); }
        .md-btn--text { background: transparent; color: var(--md-primary); padding: 0 14px; }
        .md-btn--text:hover { background: var(--md-primary-alpha); }
        .md-btn--danger { background: var(--md-error); color: var(--md-on-error); }
        .md-btn--danger:hover { background: var(--md-error-hover); }
        .md-btn--sm { height: 32px; padding: 0 16px; font-size: 13px; }
        .md-btn[disabled] { opacity: 0.5; cursor: not-allowed; }
        .md-icon-btn {
            display: inline-flex; align-items: center; justify-content: center;
            width: 40px; height: 40px; border-radius: 50%; border: none; background: transparent;
            color: var(--md-on-surface-variant); cursor: pointer; flex-shrink: 0;
            transition: background 0.15s, color 0.15s; text-decoration: none;
        }
        .md-icon-btn:hover { background: rgba(26, 27, 32, 0.08); }
        .md-icon-btn svg { width: 20px; height: 20px; fill: currentColor; }
        .md-icon-btn--sm { width: 32px; height: 32px; }
        .md-icon-btn--sm svg { width: 18px; height: 18px; }
        .md-icon-btn--danger { color: var(--md-error); }
        .md-icon-btn--danger:hover { background: rgba(186, 26, 26, 0.08); }
        .md-btn:focus-visible, .md-icon-btn:focus-visible, .md-nav-item:focus-visible {
            outline: 2px solid var(--md-primary); outline-offset: 2px;
        }

        /* ---------- 表单控件 ---------- */
        .md-field { display: flex; flex-direction: column; gap: 6px; margin-bottom: 16px; }
        .md-field > label, .md-field-label {
            font-size: 12px; font-weight: 500; color: var(--md-on-surface-variant); letter-spacing: 0.2px;
        }
        .md-input, .md-select, .md-textarea {
            width: 100%; padding: 10px 14px; border-radius: var(--md-radius-sm);
            border: 1px solid var(--md-outline); background: var(--md-surface);
            color: var(--md-on-surface); font: inherit; font-size: 14px;
            transition: border-color 0.15s, box-shadow 0.15s;
        }
        .md-input:focus, .md-select:focus, .md-textarea:focus {
            outline: none; border-color: var(--md-primary);
            box-shadow: 0 0 0 1px var(--md-primary);
        }
        .md-input::placeholder { color: var(--md-on-surface-variant); opacity: 0.65; }
        .md-input[disabled], .md-select[disabled] { background: var(--md-surface-container); color: var(--md-on-surface-variant); cursor: not-allowed; }
        .md-textarea { min-height: 80px; resize: vertical; }
        .md-hint { font-size: 12px; color: var(--md-on-surface-variant); line-height: 1.5; }
        .md-field--grid { display: grid; grid-template-columns: 1fr 1fr; gap: 2px 16px; }
        .md-field--grid .md-field { margin-bottom: 12px; }
        .md-field--grid .md-field--full { grid-column: 1 / -1; }

        /* ---------- 开关 ---------- */
        .md-switch { position: relative; display: inline-flex; align-items: center; cursor: pointer; vertical-align: middle; }
        .md-switch input { position: absolute; opacity: 0; width: 0; height: 0; }
        .md-switch-track {
            position: relative; display: inline-block; width: 46px; height: 28px;
            border-radius: var(--md-radius-full); background: var(--md-surface-container-high);
            border: 2px solid var(--md-outline); transition: background 0.18s, border-color 0.18s;
        }
        .md-switch-track::after {
            content: ''; position: absolute; top: 50%; left: 4px; transform: translateY(-50%);
            width: 14px; height: 14px; border-radius: 50%; background: var(--md-outline);
            transition: left 0.18s, width 0.18s, height 0.18s, background 0.18s;
        }
        .md-switch input:checked + .md-switch-track { background: var(--md-primary); border-color: var(--md-primary); }
        .md-switch input:checked + .md-switch-track::after {
            left: 18px; width: 20px; height: 20px; background: var(--md-on-primary);
        }
        .md-switch input:focus-visible + .md-switch-track { box-shadow: 0 0 0 3px rgba(67, 85, 185, 0.25); }

        /* ---------- 复选框芯片（文本/图片、推理等勾选项，MD3 filter chip 风格） ---------- */
        .md-check-row { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
        .md-check-chip {
            display: inline-flex; align-items: center; gap: 7px; height: 32px;
            padding: 0 13px; border-radius: var(--md-radius-full);
            border: 1px solid var(--md-outline-variant); background: var(--md-surface);
            color: var(--md-on-surface-variant); font-size: 13px; font-weight: 500;
            cursor: pointer; user-select: none; transition: background .15s, border-color .15s, color .15s;
        }
        .md-check-chip:hover { border-color: var(--md-primary); }
        .md-check-chip input[type="checkbox"] {
            width: 16px; height: 16px; margin: 0; accent-color: var(--md-primary);
            cursor: pointer; flex: none;
        }
        .md-check-chip:has(input:checked) {
            background: var(--md-primary-container); border-color: var(--md-primary);
            color: var(--md-on-primary-container); font-weight: 600;
        }
        .md-check-chip input:focus-visible { outline: 2px solid var(--md-primary); outline-offset: 2px; }
        .md-inline-add { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin: 8px 0 4px; }
        .md-inline-add .md-input { flex: 1; min-width: 180px; height: 32px; padding: 0 12px; font-size: 13px; }

        /* ---------- 支持的思考强度（推理总开关 + 7 档复选 + 可编辑接口取值） ---------- */
        .md-reasoning-block { display: flex; flex-direction: column; gap: 6px; }
        .md-reasoning-top { display: flex; align-items: center; gap: 10px; }
        .md-reasoning-top label:first-child { font-size: 13px; font-weight: 600; color: var(--md-on-surface-variant); }
        .md-reasoning-sub { font-size: 12px; font-weight: 600; color: var(--md-on-surface-variant); margin-top: 2px; }
        .md-strength-values { display: grid; grid-template-columns: repeat(auto-fill, minmax(168px, 1fr)); gap: 6px 10px; margin-top: 2px; }
        .md-strength-value-row { display: flex; align-items: center; gap: 8px; font-size: 12px; color: var(--md-on-surface-variant); }
        .md-strength-value-row > span { width: 34px; flex: none; text-align: right; }
        .md-strength-value-row .md-input { height: 30px; padding: 0 9px; font-size: 12px; flex: 1; min-width: 0; }
        .md-reasoning-block.is-off .md-strength-chips,
        .md-reasoning-block.is-off .md-strength-values { opacity: .55; }

        /* ---------- 状态芯片 ---------- */
        .md-chip {
            display: inline-flex; align-items: center; gap: 6px; height: 26px; padding: 0 10px;
            border-radius: var(--md-radius-sm); background: var(--md-surface-container-high);
            color: var(--md-on-surface-variant); font-size: 12px; font-weight: 500; white-space: nowrap;
        }
        .md-chip::before { content: ''; width: 7px; height: 7px; border-radius: 50%; background: currentColor; opacity: 0.8; }
        .md-chip--ok { background: var(--md-success-container); color: var(--md-on-success-container); }
        .md-chip--warn { background: var(--md-warning-container); color: var(--md-on-warning-container); }
        .md-chip--error { background: var(--md-error-container); color: var(--md-on-error-container); }
        .md-chip--neutral { background: var(--md-surface-container-high); color: var(--md-on-surface-variant); }
        .md-chip--primary { background: var(--md-primary-container); color: var(--md-on-primary-container); }

        /* ---------- 数据表格 ---------- */
        .md-table-wrap {
            background: var(--md-surface); border-radius: var(--md-radius-lg);
            box-shadow: var(--md-shadow-1); overflow-x: auto; margin-bottom: 20px;
        }
        table.md-table { width: 100%; border-collapse: collapse; font-size: 13.5px; }
        .md-table th {
            padding: 12px 16px; text-align: left; font-size: 12px; font-weight: 600;
            color: var(--md-on-surface-variant); border-bottom: 1px solid var(--md-outline-variant);
            white-space: nowrap;
        }
        .md-table td { padding: 12px 16px; border-bottom: 1px solid var(--md-outline-variant); vertical-align: middle; white-space: nowrap; }
        .md-table tbody tr { transition: background 0.12s; }
        .md-table tbody tr:hover { background: var(--md-surface-container-low); }
        .md-table tbody tr:last-child td { border-bottom: none; }
        .md-cell-actions { display: flex; gap: 2px; justify-content: flex-end; align-items: center; flex-wrap: nowrap; min-width: max-content; }

        /* ---------- 对话框 ---------- */
        .md-dialog-overlay {
            position: fixed; inset: 0; z-index: 100; display: none;
            align-items: center; justify-content: center; padding: 20px;
            background: rgba(16, 17, 24, 0.55);
        }
        .md-dialog-overlay.open { display: flex; }
        .md-dialog {
            background: var(--md-surface-container-high); border-radius: 24px; padding: 24px;
            width: min(560px, 100%); max-height: 86vh; overflow-y: auto;
            box-shadow: var(--md-shadow-2); animation: mdPop 0.16s ease-out;
        }
        @keyframes mdPop {
            from { opacity: 0; transform: scale(0.96) translateY(8px); }
            to { opacity: 1; transform: none; }
        }
        .md-dialog-title { font-size: 20px; font-weight: 600; margin: 0 0 6px; }
        .md-dialog-body { font-size: 14px; color: var(--md-on-surface-variant); margin-bottom: 4px; line-height: 1.6; }
        .md-dialog-actions { display: flex; justify-content: flex-end; gap: 8px; margin-top: 20px; }
        /* W241 遗留修复：弹窗整体滚动时操作按钮（保存/取消）sticky 固定在底部，
           内容超过 86vh 也不会被裁到滚动区外，用户无需滚到底就能点保存。
           W243 补：模型编辑弹窗 footer 用 .mec-foot 类名（含「测试模型」按钮），
           一并纳入 sticky 规则，避免再漏。 */
        .md-dialog .md-dialog-actions,
        .md-dialog .mec-foot {
            position: sticky; bottom: -24px;
            margin: 20px -24px -24px; padding: 12px 24px;
            background: var(--md-surface-container-high);
            border-top: 1px solid var(--md-outline-variant, #c9c9d3);
            border-radius: 0 0 24px 24px;
        }

        /* ---------- 横幅提示 ---------- */
        .md-banner {
            display: flex; align-items: flex-start; gap: 10px; padding: 12px 16px;
            border-radius: var(--md-radius-md); margin-bottom: 16px; font-size: 13.5px; line-height: 1.55;
        }
        .md-banner svg { width: 18px; height: 18px; fill: currentColor; flex-shrink: 0; margin-top: 2px; }
        .md-banner--error { background: var(--md-error-container); color: var(--md-on-error-container); }
        .md-banner--info { background: var(--md-primary-container); color: var(--md-on-primary-container); }
        .md-banner--warn { background: var(--md-warning-container); color: var(--md-on-warning-container); }

        /* ---------- 卡片 / 统计 / 空状态 ---------- */
        .md-card {
            background: var(--md-surface); border-radius: var(--md-radius-lg);
            box-shadow: var(--md-shadow-1); padding: 20px 22px; margin-bottom: 20px;
        }
        .md-card-header { display: flex; align-items: center; justify-content: space-between; gap: 12px; margin-bottom: 14px; }
        .md-card-title { font-size: 15px; font-weight: 600; margin: 0; }
        .md-stats { display: grid; grid-template-columns: repeat(auto-fit, minmax(200px, 1fr)); gap: 16px; margin-bottom: 20px; }
        .md-stat-card { background: var(--md-surface); border-radius: var(--md-radius-lg); box-shadow: var(--md-shadow-1); padding: 20px; }
        .md-stat-card .n { font-size: 26px; font-weight: 700; line-height: 1.2; }
        .md-stat-card .l { font-size: 12.5px; color: var(--md-on-surface-variant); margin-top: 4px; }
        .md-stat-card a { color: inherit; text-decoration: none; }
        .md-stat-card a:hover { text-decoration: underline; }
        .md-empty {
            background: var(--md-surface); border-radius: var(--md-radius-lg); box-shadow: var(--md-shadow-1);
            text-align: center; padding: 56px 24px; margin-bottom: 20px;
        }
        .md-empty svg { width: 44px; height: 44px; fill: var(--md-on-surface-variant); opacity: 0.45; margin-bottom: 12px; }
        .md-empty-title { font-size: 16px; font-weight: 600; }
        .md-empty-sub { font-size: 13px; color: var(--md-on-surface-variant); margin-top: 4px; }

        /* ---------- 服务商卡片（2026-12-23 服务卡片式改版） ---------- */
        .md-card-stack { display: flex; flex-direction: column; gap: 16px; }
        .provider-card { padding: 18px 20px; }
        .provider-card .md-card-header { margin-bottom: 10px; }
        .provider-section-title {
            display: flex; align-items: center; gap: 8px; font-size: 13px; font-weight: 600;
            color: var(--md-on-surface-variant); margin: 0 0 8px;
        }
        /* 连接方式/模型两块改为通栏色带：负外边距贴卡片两缘、去圆角，
           消掉「白卡里套灰盒、灰盒里套白输入框」的同 concentric 嵌套观感（用户报滚动后一层套一层） */
        .provider-rows {
            background: var(--md-surface-container-high);
            margin: 6px -20px; padding: 6px 20px; border-radius: 0;
            display: flex; flex-direction: column;
        }
        .provider-row {
            display: flex; align-items: center; gap: 12px; padding: 9px 0;
            border-bottom: 1px solid rgba(26, 27, 32, 0.07);
        }
        .provider-row:last-child { border-bottom: none; }
        .provider-label { flex: 0 0 96px; font-size: 13px; color: var(--md-on-surface-variant); }
        .provider-saved { color: var(--md-success, #1e8e3e); font-size: 12.5px; white-space: nowrap; }
        .provider-models {
            background: var(--md-surface-container-high);
            margin: 4px -20px; padding: 4px 20px; border-radius: 0;
            display: flex; flex-direction: column;
        }
        .provider-model-row {
            display: flex; align-items: center; gap: 8px; padding: 9px 0;
            border-bottom: 1px solid rgba(26, 27, 32, 0.07); flex-wrap: wrap;
        }
        .provider-model-row:last-child { border-bottom: none; }
        .provider-model-name { font-family: ui-monospace, SFMono-Regular, Consolas, "Courier New", monospace; font-size: 13px; font-weight: 600; }
        .model-config { border-top: 1px dashed rgba(26, 27, 32, 0.15); padding: 12px 0 4px; }
        .provider-footer { margin-top: 14px; }
        /* 窄屏抽屉 off-canvas 时卡片内边距变 16/14，通栏色带负外边距须同缩，否则出血过头 */
        @media (max-width: 960px) {
            .provider-rows { margin-left: -14px; margin-right: -14px; padding-left: 14px; padding-right: 14px; }
            .provider-models { margin-left: -14px; margin-right: -14px; padding-left: 14px; padding-right: 14px; }
        }

        /* ---------- Toast ---------- */
        #mdToastHost {
            position: fixed; bottom: 24px; left: 50%; transform: translateX(-50%); z-index: 200;
            display: flex; flex-direction: column; gap: 8px; align-items: center; pointer-events: none;
        }
        .md-toast {
            background: #23242e; color: #f2f1f6; padding: 10px 18px; border-radius: var(--md-radius-sm);
            font-size: 13px; box-shadow: var(--md-shadow-2); opacity: 0; transform: translateY(8px);
            transition: opacity 0.18s, transform 0.18s; max-width: min(480px, calc(100vw - 32px));
        }
        .md-toast.show { opacity: 1; transform: none; }

        /* ---------- 响应式：窄屏抽屉改 Off-canvas ---------- */
        @media (max-width: 960px) {
            .md-drawer {
                position: fixed; left: 0; top: 0; bottom: 0; height: 100vh; z-index: 60;
                transform: translateX(-100%); transition: transform 0.2s ease; box-shadow: none;
            }
            body.md-drawer-open .md-drawer { transform: translateX(0); box-shadow: var(--md-shadow-2); }
            .md-scrim {
                display: none; position: fixed; inset: 0; z-index: 50; background: rgba(0, 0, 0, 0.35);
            }
            body.md-drawer-open .md-scrim { display: block; }
            .md-content { padding: 16px 14px 40px; }
            .md-field--grid { grid-template-columns: 1fr; }
            .md-userchip-meta { display: none; }
        }
        @media (min-width: 961px) {
            .md-topbar-burger { display: none; }
            .md-scrim { display: none !important; }
        }
    </style>
</head>
<body data-flash-message="">
<mdui-layout class="md-shell" style="display:block;">
    @if(!isset($portalLayout) || empty($portalLayout))
    <mdui-navigation-drawer contained class="md-drawer" id="mdDrawer" close-on-esc close-on-overlay-click>
        <div class="md-drawer-brand">
            <div class="md-logo">AI</div>
            <div class="md-brand-text">AI API Center<small>vLLM 排队中间件</small></div>
        </div>
        <mdui-list class="md-nav">
            <mdui-list-item href="/admin" @if(isset($active) && $active == 'dashboard')active @endif><span slot="icon" class="md-nav-ico"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M3 13h8V3H3v10zm0 8h8v-6H3v6zm10 0h8V11h-8v10zm0-18v6h8V3h-8z"/></svg></span>控制台</mdui-list-item>
            <mdui-list-item href="/admin/api-keys" @if(isset($active) && $active == 'api-keys')active @endif><span slot="icon" class="md-nav-ico"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12.65 10C11.83 7.67 9.61 6 7 6c-3.31 0-6 2.69-6 6s2.69 6 6 6c2.61 0 4.83-1.67 5.65-4H17v4h4v-4h2v-4H12.65zM7 14c-1.1 0-2-.9-2-2s.9-2 2-2 2 .9 2 2-.9 2-2 2z"/></svg></span>API Key 管理</mdui-list-item>
            <mdui-list-item href="/admin/backends" @if(isset($active) && $active == 'backends')active @endif><span slot="icon" class="md-nav-ico"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M20 13H4c-.55 0-1 .45-1 1v6c0 .55.45 1 1 1h16c.55 0 1-.45 1-1v-6c0-.55-.45-1-1-1zm2-3H2v2h20v-2zM12 1C7.58 1 4 2.79 4 5v5h16V5c0-2.21-3.58-4-8-4zm-2 7H8c-.55 0-1-.45-1-1s.45-1 1-1h2c.55 0 1 .45 1 1s-.45 1-1 1zm4 0c-.55 0-1-.45-1-1s.45-1 1-1 1 .45 1 1-.45 1-1 1z"/></svg></span>GPU 后端</mdui-list-item>
            <mdui-list-item href="/admin/models" @if(isset($active) && $active == 'models')active @endif><span slot="icon" class="md-nav-ico"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M21 3H3c-1.1 0-2 .9-2 2v14c0 1.1.9 2 2 2h18c1.1 0 2-.9 2-2V5c0-1.1-.9-2-2-2zm0 16H3V5h18v14zM5 15h14v3H5zm0-4h4v3H5zm6 0h4v3h-4zm6 0h2v3h-2z"/></svg></span>模型管理</mdui-list-item>
            <mdui-list-item href="/admin/users" @if(isset($active) && $active == 'users')active @endif><span slot="icon" class="md-nav-ico"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M16 11c1.66 0 2.99-1.34 2.99-3S17.66 5 16 5c-1.66 0-3 1.34-3 3s1.34 3 3 3zm-8 0c1.66 0 2.99-1.34 2.99-3S9.66 5 8 5C6.34 5 5 6.34 5 8s1.34 3 3 3zm0 2c-2.33 0-7 1.17-7 3.5V19h14v-2.5c0-2.33-4.67-3.5-7-3.5zm8 0c-.29 0-.62.02-.97.05 1.16.84 1.97 1.97 1.97 3.45V19h6v-2.5c0-2.33-4.67-3.5-7-3.5z"/></svg></span>管理员账号</mdui-list-item>
            <mdui-list-item href="/admin/requests" @if(isset($active) && $active == 'requests')active @endif><span slot="icon" class="md-nav-ico"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M19 3h-1V1h-2v2H8V1H6v2H5c-1.11 0-1.99.9-1.99 2L3 19c0 1.1.89 2 2 2h14c1.1 0 2-.9 2-2V5c0-1.1-.9-2-2-2zm0 16H5V8h14v11zM7 10h5v5H7z"/></svg></span>访问申请</mdui-list-item>
            <mdui-list-item href="/admin/stats" @if(isset($active) && $active == 'stats')active @endif><span slot="icon" class="md-nav-ico"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M5 9.2h3V19H5zM10.6 5h2.8v14h-2.8zm5.6 8H19v6h-2.8z"/></svg></span>用量统计</mdui-list-item>
            <mdui-list-item href="/admin/usage" @if(isset($active) && $active == 'usage')active @endif><span slot="icon" class="md-nav-ico"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M18 17H6v-2h12v2zm0-4H6v-2h12v2zm0-4H6V7h12v2zM3 22l1.5-1.5L6 22l1.5-1.5L9 22l1.5-1.5L12 22l1.5-1.5L15 22l1.5-1.5L18 22l1.5-1.5L21 22V2l-1.5 1.5L18 2l-1.5 1.5L15 2l-1.5 1.5L12 2l-1.5 1.5L9 2 7.5 3.5 6 2 4.5 3.5 3 2v20z"/></svg></span>调用流水</mdui-list-item>
            <mdui-list-item href="/admin/settings" @if(isset($active) && $active == 'settings')active @endif><span slot="icon" class="md-nav-ico"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M19.14 12.94c.04-.3.06-.61.06-.94 0-.32-.02-.64-.07-.94l2.03-1.58c.18-.14.23-.41.12-.61l-1.92-3.32c-.12-.22-.37-.29-.59-.22l-2.39.96c-.5-.38-1.03-.7-1.62-.94l-.36-2.54c-.04-.24-.24-.41-.48-.41h-3.84c-.24 0-.43.17-.47.41l-.36 2.54c-.59.24-1.13.57-1.62.94l-2.39-.96c-.22-.08-.47 0-.59.22L2.74 8.87c-.12.21-.08.47.12.61l2.03 1.58c-.05.3-.09.63-.09.94s.02.64.07.94l-2.03 1.58c-.18.14-.23.41-.12.61l1.92 3.32c.12.22.37.29.59.22l2.39.96c.5.38 1.03.7 1.62.94l.36 2.54c.05.24.24.41.48.41h3.84c.24 0 .44-.17.47-.41l.36-2.54c.59-.24 1.13-.56 1.62-.94l2.39.96c.22.08.47 0 .59-.22l1.92-3.32c.12-.22.07-.47-.12-.61l-2.01-1.58zM12 15.6c-1.98 0-3.6-1.62-3.6-3.6s1.62-3.6 3.6-3.6 3.6 1.62 3.6 3.6-1.62 3.6-3.6 3.6z"/></svg></span>系统设置</mdui-list-item>
        </mdui-list>
        <div class="md-drawer-foot">
            <div class="md-foot-card">
                <div class="md-foot-title">快速接入</div>
                <div class="md-foot-sub">新建 API Key → 添加 GPU 后端 → 客户端 baseURL 指向本服务 /v1</div>
            </div>
        </div>
    </mdui-navigation-drawer>
    <div class="md-scrim" onclick="mdToggleDrawer(false)"></div>
    @endif
    <mdui-layout-main class="md-main">
        <mdui-top-app-bar class="md-topbar">
            <button type="button" class="md-icon-btn md-topbar-burger" onclick="mdToggleDrawer()" aria-label="打开导航菜单">
                <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M3 18h18v-2H3v2zm0-5h18v-2H3v2zm0-7v2h18V6H3z"/></svg>
            </button>
            <mdui-top-app-bar-title class="md-topbar-title">@yield('title', '管理后台')</mdui-top-app-bar-title>
            <div class="md-topbar-right">
                @if(isset($user) && $user != null)
                <div class="md-userchip">
                    <div class="md-avatar">
                        <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 12c2.21 0 4-1.79 4-4s-1.79-4-4-4-4 1.79-4 4 1.79 4 4 4zm0 2c-2.67 0-8 1.34-8 4v2h16v-2c0-2.66-5.33-4-8-4z"/></svg>
                    </div>
                    <div class="md-userchip-meta">
                        <div class="md-userchip-name">{{ $user->getName() }}</div>
                        <div class="md-userchip-sub">{{ $user->getStaffNo() }}</div>
                    </div>
                </div>
                <a class="md-icon-btn" href="/admin/logout" title="退出登录" aria-label="退出登录">
                    <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M17 7l-1.41 1.41L18.17 11H8v2h10.17l-2.58 2.58L17 17l5-5zM4 5h8V3H4c-1.1 0-2 .9-2 2v14c0 1.1.9 2 2 2h8v-2H4V5z"/></svg>
                </a>
                @endif
            </div>
        </mdui-top-app-bar>
        <main class="md-content">
            @yield('content')
        </main>
    </mdui-layout-main>
</mdui-layout>
<div id="mdToastHost"></div>
<script>
(function () {
    function esc(s) { var d = document.createElement('div'); d.textContent = (s === null || s === undefined) ? '' : String(s); return d.innerHTML; }

    window.mdToast = function (msg) {
        // MDUI 2 snackbar（全局组件），失败兜底自绘 toast
        if (window.mdui && window.mdui.snackbar) {
            try { window.mdui.snackbar({ message: msg }); return; } catch (e) { /* 兜底 */ }
        }
        var host = document.getElementById('mdToastHost');
        var t = document.createElement('div');
        t.className = 'md-toast';
        t.textContent = msg;
        host.appendChild(t);
        requestAnimationFrame(function () { t.classList.add('show'); });
        setTimeout(function () { t.classList.remove('show'); setTimeout(function () { t.remove(); }, 240); }, 2400);
    };

    window.mdCopy = function (text) {
        var done = function () { window.mdToast('已复制到剪贴板'); };
        function fallback() {
            var ta = document.createElement('textarea');
            ta.value = text; ta.style.position = 'fixed'; ta.style.opacity = '0';
            document.body.appendChild(ta); ta.select();
            try { document.execCommand('copy'); done(); } catch (e) { window.mdToast('复制失败，请手动选择后复制'); }
            ta.remove();
        }
        if (navigator.clipboard && navigator.clipboard.writeText) {
            navigator.clipboard.writeText(text).then(done, fallback);
        } else { fallback(); }
    };

    window.mdToggleDialog = function (id) {
        var el = document.getElementById(id);
        if (!el) return;
        var opening = !el.classList.contains('open');
        el.classList.toggle('open', opening);
        if (opening) {
            var f = el.querySelector('.md-input, .md-select, .md-textarea');
            if (f) setTimeout(function () { f.focus(); }, 80);
        }
    };

    window.mdConfirm = function (msg, title) {
        // MDUI 2 原生 confirm（mdui-dialog 弹层，Promise：确认 resolve(true)、取消 reject）
        if (window.mdui && window.mdui.confirm) {
            return window.mdui.confirm({
                headline: title || '确认操作',
                description: msg,
                confirmText: '确定',
                cancelText: '取消',
                stackedActions: true,
                closeOnEsc: true,
                closeOnOverlayClick: true,
            }).then(function () { return true; }, function () { return false; });
        }
        // 兜底：自绘确认弹层（mdui 未加载时）
        return new Promise(function (resolve) {
            var ov = document.createElement('div');
            ov.className = 'md-dialog-overlay';
            ov.innerHTML =
                '<div class="md-dialog" role="dialog" aria-modal="true">' +
                '<div class="md-dialog-title">' + esc(title || '确认操作') + '</div>' +
                '<div class="md-dialog-body">' + esc(msg) + '</div>' +
                '<div class="md-dialog-actions">' +
                '<button type="button" class="md-btn md-btn--text" data-md-no>取消</button>' +
                '<button type="button" class="md-btn md-btn--danger" data-md-yes>确定</button>' +
                '</div></div>';
            document.body.appendChild(ov);
            requestAnimationFrame(function () { ov.classList.add('open'); });
            var closed = false;
            function close(val) {
                if (closed) return; closed = true;
                ov.classList.remove('open');
                setTimeout(function () { ov.remove(); }, 180);
                resolve(val);
            }
            ov.querySelector('[data-md-yes]').addEventListener('click', function () { close(true); });
            ov.querySelector('[data-md-no]').addEventListener('click', function () { close(false); });
            ov.addEventListener('click', function (e) { if (e.target === ov) close(false); });
            ov._mdEsc = function () { close(false); };
            setTimeout(function () { ov.querySelector('[data-md-no]').focus(); }, 80);
        });
    };

    window.mdToggleDrawer = function (force) {
        // MDUI 2 navigation-drawer：用 open 属性驱动开合（组件自带遮罩/动画）。
        // W247 修复：窄屏 CSS 用 body.md-drawer-open 控制 transform，
        // 原来 contained 分支只设 drawer.open 不设 body class，窄屏抽屉永远 translateX(-100%)
        // 在屏幕外（用户看到的「点了汉堡没反应」）。现在两个分支都同步 body class。
        var drawer = document.getElementById('mdDrawer');
        var open = (force === undefined)
            ? !(drawer ? drawer.open : document.body.classList.contains('md-drawer-open'))
            : !!force;
        if (drawer) drawer.open = open;
        document.body.classList.toggle('md-drawer-open', open);
    };

    // 密码框明文/密文切换（上游 API Key 等字段用；不预填掩码，避免掩码被原样提交覆盖真值）
    window.mdToggleSecret = function (id, btn) {
        var el = document.getElementById(id);
        if (!el) { return; }
        var toText = el.type === 'password';
        el.type = toText ? 'text' : 'password';
        var on = btn.querySelector('.md-eye-on');
        var off = btn.querySelector('.md-eye-off');
        if (on) { on.style.display = toText ? 'none' : ''; }
        if (off) { off.style.display = toText ? '' : 'none'; }
    };

    document.addEventListener('click', function (e) {
        var t = e.target;
        if (t && t.classList && t.classList.contains('md-dialog-overlay')) {
            if (t._mdEsc) t._mdEsc(); else t.classList.remove('open');
        }
    });
    document.addEventListener('keydown', function (e) {
        if (e.key === 'Escape') {
            var opens = document.querySelectorAll('.md-dialog-overlay.open');
            if (opens.length) {
                var last = opens[opens.length - 1];
                if (last._mdEsc) last._mdEsc(); else last.classList.remove('open');
            }
        }
    });


    // ============ 支持的思考强度：7 档多选复选 + 接口取值（对齐 127 口径） ============
    // 隐藏域 reasoningLevel = 选中强度对应的接口取值逗号串；仅选「关」提交 off；关闭/全不选提交空串清空。
    window.mdStrengthDefs = [
        { key: 'off',     label: '关',   api: '' },
        { key: 'minimal', label: '极低', api: 'minimal' },
        { key: 'low',     label: '低',   api: 'low' },
        { key: 'medium',  label: '中',   api: 'medium' },
        { key: 'high',    label: '高',   api: 'high' },
        { key: 'xhigh',   label: '超高', api: 'xhigh' },
        { key: 'max',     label: '最大', api: 'max' }
    ];

    window.mdSyncReasoningBlock = function (el) {
        if (!el) return;
        var toggle = el.querySelector('.md-reasoning-toggle');
        var hidden = el.querySelector('input[name="reasoningLevel"]');
        var on = !!(toggle && toggle.checked);
        el.classList.toggle('is-off', !on);
        var tokens = [];
        window.mdStrengthDefs.forEach(function (d) {
            var cb = el.querySelector('[data-strength="' + d.key + '"]');
            var row = el.querySelector('[data-strength-value="' + d.key + '"]');
            var active = on && cb && cb.checked;
            if (row) row.style.display = (active || d.key === 'off') ? '' : 'none';
            if (active) {
                var v = row ? String(row.querySelector('input').value || '').trim() : '';
                tokens.push(d.key === 'off' ? (v || 'off') : (v || d.api || d.key));
            }
        });
        if (hidden) hidden.value = tokens.join(',');
        if (typeof window.mdEditSyncHeader === 'function' && el.id === 'editReasoningBlock') window.mdEditSyncHeader();
    };

    window.mdInitReasoningBlock = function (el) {
        if (!el) return;
        var raw = String(el.getAttribute('data-reasoning-level') || '').trim().toLowerCase();
        window.mdStrengthDefs.forEach(function (d) {
            var row = el.querySelector('[data-strength-value="' + d.key + '"]');
            if (row) {
                var inp = row.querySelector('input');
                if (inp && inp.value === '' && d.api) inp.value = d.api;
            }
            var cb = el.querySelector('[data-strength="' + d.key + '"]');
            if (cb) cb.checked = false;
        });
        var toks = raw ? raw.split(/[,，\s]+/).filter(Boolean) : [];
        toks.forEach(function (t) {
            var hit = null;
            window.mdStrengthDefs.forEach(function (d) {
                if (d.key === t) hit = d.key;
                var row = el.querySelector('[data-strength-value="' + d.key + '"]');
                if (row && String(row.querySelector('input').value || '').trim() === t) hit = d.key;
            });
            if (hit) {
                var cb = el.querySelector('[data-strength="' + hit + '"]');
                if (cb) cb.checked = true;
            }
        });
        var toggle = el.querySelector('.md-reasoning-toggle');
        if (toggle) toggle.checked = !!el.querySelector('[data-strength]:checked');
        window.mdSyncReasoningBlock(el);
    };

    document.addEventListener('DOMContentLoaded', function () {
        document.querySelectorAll('.md-reasoning-block').forEach(function (el) {
            window.mdInitReasoningBlock(el);
        });
    });

    // 强度复选变化：勾了任一档但总开关未开时自动打开总开关
    window.mdStrengthChanged = function (el) {
        var toggle = el.querySelector('.md-reasoning-toggle');
        if (toggle && !toggle.checked && el.querySelector('[data-strength]:checked')) toggle.checked = true;
        window.mdSyncReasoningBlock(el);
    };

    // 总开关切换：关→清空勾选并提交空串；开→无选中时默认「中」
    window.mdToggleReasoning = function (el) {
        var toggle = el.querySelector('.md-reasoning-toggle');
        if (!toggle.checked) {
            el.querySelectorAll('[data-strength]').forEach(function (cb) { cb.checked = false; });
        } else if (!el.querySelector('[data-strength]:checked')) {
            var mid = el.querySelector('[data-strength="medium"]');
            if (mid) mid.checked = true;
        }
        window.mdSyncReasoningBlock(el);
    };

    var fm = document.body.getAttribute('data-flash-message');
    if (fm) window.mdToast(fm);
})();
</script>
</body>
</html>
