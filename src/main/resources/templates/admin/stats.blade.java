@extends('admin.layout')

@section('title', '用量统计')

@section('content')
@if(!empty($message))
<div class="md-banner md-banner--info">
    <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm1 15h-2v-6h2v6zm0-8h-2V7h2v2z"/></svg>
    <div>{{ $message }}</div>
</div>
@endif

<div class="md-stats">
    <div class="md-stat-card">
        <div class="n">{{ $stats->total() }}</div>
        <div class="l">{{ $windowDays }} 天窗口内总请求</div>
    </div>
    <div class="md-stat-card">
        <div class="n">{{ $stats->admitted() }}</div>
        <div class="l">放行（ADMITTED）</div>
    </div>
    <div class="md-stat-card">
        <div class="n">{{ $stats->illegal() }}</div>
        <div class="l">不合法请求（缺 session-id）</div>
    </div>
    <div class="md-stat-card">
        <div class="n">{{ $stats->abandoned() }}</div>
        <div class="l">排队置空（abandoned）</div>
    </div>
    <div class="md-stat-card">
        <div class="n">{{ $stats->rejected() }}</div>
        <div class="l">准入拒绝</div>
    </div>
    <div class="md-stat-card">
        <div class="n">{{ $stats->forwardError() }}</div>
        <div class="l">转发失败</div>
    </div>
</div>

<div class="md-card">
    <div class="md-card-header">
        <h2 class="md-card-title">等待与执行时间</h2>
    </div>
    <div class="md-stats" style="margin-bottom: 0;">
        <div class="md-stat-card">
            <div class="n">{{ $stats->avgWaitMillis() }} ms</div>
            <div class="l">平均排队等待</div>
        </div>
        <div class="md-stat-card">
            <div class="n">{{ $stats->maxWaitMillis() }} ms</div>
            <div class="l">最大排队等待</div>
        </div>
        <div class="md-stat-card">
            <div class="n">{{ $stats->avgExecMillis() }} ms</div>
            <div class="l">平均执行时间</div>
        </div>
        <div class="md-stat-card">
            <div class="n">{{ $stats->maxExecMillis() }} ms</div>
            <div class="l">最大执行时间</div>
        </div>
    </div>
</div>

<div class="md-card">
    <div class="md-card-header">
        <h2 class="md-card-title">Token 消耗</h2>
    </div>
    <div class="md-stats" style="margin-bottom: 0;">
        <div class="md-stat-card">
            <div class="n">{{ sprintf('%.2f', $stats->totalTokens() / 1000000.0) }} M</div>
            <div class="l">总 token 消耗（{{ $windowDays }} 天，1M = 100 万 token）</div>
        </div>
        <div class="md-stat-card">
            <div class="n">{{ sprintf('%.2f', $stats->promptTokenSum() / 1000000.0) }} M</div>
            <div class="l">输入 token（prompt）</div>
        </div>
        <div class="md-stat-card">
            <div class="n">{{ sprintf('%.2f', $stats->completionTokenSum() / 1000000.0) }} M</div>
            <div class="l">输出 token（completion）</div>
        </div>
    </div>
    <p class="muted" style="margin: 12px 0 0;">
        仅统计放行（ADMITTED）记录；上游未返回 usage 的请求记 0。
    </p>
</div>

<div class="md-card">
    <div class="md-card-header">
        <h2 class="md-card-title">数据保留与清理</h2>
    </div>
    <p class="muted" style="margin: 0 0 12px;">
        统计窗口 {{ $windowDays }} 天，保留窗口 {{ $retentionDays }} 天（只清统计类 request_logs，绝不碰 api_keys / admin_users 主数据）。
    </p>
    <form method="post" action="/admin/stats/purge" style="display:inline;">
        <button type="submit" class="md-btn md-btn--tonal">立即清理过期日志</button>
    </form>
</div>

<div class="md-card">
    <div class="md-card-header">
        <h2 class="md-card-title">统计口径说明</h2>
    </div>
    <ul class="muted" style="margin: 0; padding-left: 20px; line-height: 1.7;">
        <li><b>不合法请求</b>：携带合法 API Key 但缺 <span class="mono">x-session-id</span>（进排队前置校验即失败）。</li>
        <li><b>排队置空（abandoned）</b>：客户端收到 503+Retry-After 后按指引重试，同 session 在窗口内没有出现放行记录 → 视为旧请求被放弃。服务端无法直接感知客户端放弃，此为启发式推断。</li>
        <li><b>等待时间</b>：从准入决策点到放行之间的毫秒数，含队列自旋等待。</li>
        <li><b>执行时间</b>：从转发起点到响应体读完的毫秒数。</li>
    </ul>
</div>
@endsection