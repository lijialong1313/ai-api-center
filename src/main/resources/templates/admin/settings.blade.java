@extends('admin.layout')

@section('title', '系统设置')

@section('content')
@if(!empty($message))
<div class="md-banner md-banner--info">
    <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm1 15h-2v-6h2v6zm0-8h-2V7h2v2z"/></svg>
    <div>{{ $message }}</div>
</div>
@endif

<div class="md-card">
    <div class="md-card-header">
        <h2 class="md-card-title">健康巡检阈值（需求 3/4）</h2>
    </div>
    <form method="post" action="/admin/settings/save">
        <input type="hidden" name="key" value="gpu.health.fail_threshold">
        <div class="md-field">
            <label class="md-field-label">连续失败自动下线阈值（次）</label>
            <mdui-text-field name="value" type="number" min="1" max="100" value="{{ $failThreshold }}" variant="outlined" style="max-width: 200px;"></mdui-text-field>
            <div class="md-hint">后端连续探测失败达到该次数后自动下线（enabled=false）；探测恢复后自动重新启用。当前值：{{ $failThreshold }}</div>
        </div>
        <mdui-button type="submit" variant="tonal">保存阈值</mdui-button>
    </form>

    <hr style="margin: 20px 0; border: none; border-top: 1px solid var(--md-outline-variant);">

    <form method="post" action="/admin/settings/save">
        <input type="hidden" name="key" value="gpu.health.interval_seconds">
        <div class="md-field">
            <label class="md-field-label">自动健康检查间隔（秒）</label>
            <mdui-text-field name="value" type="number" min="5" max="3600" value="{{ $healthInterval }}" variant="outlined" style="max-width: 200px;"></mdui-text-field>
            <div class="md-hint">定时巡检的触发间隔（实际由调度器固定 30s 触发，内部按此值节流）。当前值：{{ $healthInterval }}</div>
        </div>
        <mdui-button type="submit" variant="tonal">保存间隔</mdui-button>
    </form>

    <hr style="margin: 20px 0; border: none; border-top: 1px solid var(--md-outline-variant);">

    <form method="post" action="/admin/settings/health-check" style="display:inline;">
        <mdui-button type="submit" variant="outlined">立即触发一次健康巡检</mdui-button>
    </form>
</div>

<div class="md-card">
    <div class="md-card-header">
        <h2 class="md-card-title">全部设置项（{{ count($settings) }}）</h2>
    </div>
    @if(empty($settings))
    <p class="muted" style="margin:0;">暂无自定义设置，全部走默认值。</p>
    @else
    <div class="md-table-wrap" style="box-shadow: none; margin-bottom: 0;">
        <table class="md-table">
            <thead><tr><th>键</th><th>值</th><th>分组</th><th>说明</th></tr></thead>
            <tbody>
            @foreach($settings as $s)
            <tr>
                <td class="mono">{{ $s->getKey() }}</td>
                <td class="mono">{{ $s->getValue() }}</td>
                <td>{{ $s->getGroup() ?: '—' }}</td>
                <td class="muted">{{ $s->getDescription() ?: '—' }}</td>
            </tr>
            @endforeach
            </tbody>
        </table>
    </div>
    @endif
</div>
@endsection
