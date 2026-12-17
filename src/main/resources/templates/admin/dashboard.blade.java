@extends('admin.layout')

@section('title', '控制台')

@section('content')
<div class="md-stats">
    <div class="md-stat-card">
        <div class="n">{{ $enabledKeyCount }} / {{ $keyCount }}</div>
        <div class="l"><a href="/admin/api-keys">可用 API Key / 全部</a></div>
    </div>
    <div class="md-stat-card">
        <div class="n">{{ $enabledBackendCount }} / {{ $backendCount }}</div>
        <div class="l"><a href="/admin/backends">参与调度的 GPU 后端 / 全部</a></div>
    </div>
    <div class="md-stat-card">
        <div class="n">{{ $totalCapacity }}</div>
        <div class="l">当前可用槽位总数（in-flight 上限）</div>
    </div>
    <div class="md-stat-card">
        <div class="n">{{ $adminCount }}</div>
        <div class="l"><a href="/admin/users">可用管理员</a></div>
    </div>
</div>

<div class="md-card">
    <div class="md-card-header">
        <h2 class="md-card-title">快速开始</h2>
    </div>
    <div class="md-banner md-banner--info">
        <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm1 15h-2v-6h2v6zm0-8h-2V7h2v2z"/></svg>
        <div>三步接入：新建 Key → 配置后端 → 客户端接入</div>
    </div>
    <ol class="muted" style="padding-left: 20px; margin: 12px 0 0;">
        <li>在 <a href="/admin/api-keys" style="color: var(--md-primary);">API Key 管理</a> 新建一个 Key，复制明文用于客户端配置。</li>
        <li>在 <a href="/admin/backends" style="color: var(--md-primary);">GPU 后端</a> 填入 vLLM 地址与容量（多数后端容量为 1），并执行一次健康检查。</li>
        <li>把 DSH 的 Provider baseURL 指向本中间件的 <span class="mono">/v1</span>，API Key 填第 1 步得到的值，并确保请求头带 <span class="mono">x-session-id</span>。</li>
    </ol>
</div>

<div class="md-card">
    <div class="md-card-header">
        <h2 class="md-card-title">部署模式说明</h2>
    </div>
    <p class="muted" style="margin: 0 0 12px;">队列驱动由 <span class="mono">application.yml</span> 的 <span class="mono">jaravel.queue.driver</span> 决定，四种组合共用同一套业务代码：</p>
    <div class="md-table-wrap" style="box-shadow: none; margin-bottom: 0;">
        <table class="md-table">
            <thead>
            <tr><th>部署模式</th><th>队列驱动</th><th>协调状态</th><th>必需模块</th></tr>
            </thead>
            <tbody>
            <tr><td>单机 · 无 Redis</td><td><span class="mono">sync</span></td><td>JVM 内存</td><td><span class="mono">starter</span></td></tr>
            <tr><td>单机 · 有 Redis</td><td><span class="mono">redis</span></td><td>Redis</td><td><span class="mono">starter + redis</span></td></tr>
            <tr><td>多机 · 无 Redis</td><td><span class="mono">database</span></td><td>共享库 jobs 表</td><td><span class="mono">starter + queue-database</span></td></tr>
            <tr><td>多机 · 有 Redis</td><td><span class="mono">redis</span></td><td>Redis（原子 + 分布式锁）</td><td><span class="mono">starter + redis</span></td></tr>
            </tbody>
        </table>
    </div>
</div>
@endsection