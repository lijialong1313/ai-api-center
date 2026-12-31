@extends('admin.layout')

@section('title', '调用流水')

@section('content')
@if(!empty($message))
<div class="md-banner md-banner--info">
    <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm1 15h-2v-6h2v6zm0-8h-2V7h2v2z"/></svg>
    <div>{{ $message }}</div>
</div>
@endif

{{-- 顶部统计卡（参考站「调用流水」）：14 天保留窗口内全站聚合 --}}
<div class="md-stats">
    <div class="md-stat-card">
        <div class="n">{{ $totals->total }}</div>
        <div class="l">调用总数</div>
    </div>
    <div class="md-stat-card">
        <div class="n">{{ $totals->success }}</div>
        <div class="l">成功调用</div>
    </div>
    <div class="md-stat-card">
        <div class="n">{{ $totals->failure }}</div>
        <div class="l">失败数</div>
    </div>
    <div class="md-stat-card">
        <div class="n">{{ $totals->timeout }}</div>
        <div class="l">超时数</div>
    </div>
    <div class="md-stat-card">
        <div class="n">{{ sprintf('%.2f', $totals->totalTokensM()) }} M</div>
        <div class="l">总 Token</div>
    </div>
    <div class="md-stat-card">
        <div class="n">{{ sprintf('%.2f', $totals->promptTokensM()) }} M</div>
        <div class="l">输入 Token</div>
    </div>
    <div class="md-stat-card">
        <div class="n">{{ sprintf('%.2f', $totals->completionTokensM()) }} M</div>
        <div class="l">输出 Token</div>
    </div>
</div>

{{-- 筛选条：状态 / 模型 / 查询 / 重置（参考站排版） --}}
<div class="md-card">
    <div class="md-card-header">
        <h2 class="md-card-title">筛选</h2>
        <a class="md-btn md-btn--tonal" href="/admin/usage/export?outcome={{ $outcomeQ }}&model={{ $modelQ }}">导出记录</a>
    </div>
    <form method="get" action="/admin/usage" style="display:flex;gap:12px;flex-wrap:wrap;align-items:flex-end;">
        <div>
            <label class="muted" style="display:block;font-size:12px;margin-bottom:4px;">状态</label>
            <mdui-select name="outcome" variant="outlined">
                <mdui-menu-item value="" @if($outcome === '' || $outcome === null)selected@endif>全部状态</mdui-menu-item>
                <mdui-menu-item value="ADMITTED" @if($outcome === 'ADMITTED')selected@endif>放行（ADMITTED）</mdui-menu-item>
                <mdui-menu-item value="REJECTED" @if($outcome === 'REJECTED')selected@endif>准入拒绝（REJECTED）</mdui-menu-item>
                <mdui-menu-item value="FORWARD_ERROR" @if($outcome === 'FORWARD_ERROR')selected@endif>转发失败（FORWARD_ERROR）</mdui-menu-item>
                <mdui-menu-item value="QUEUE_ABANDONED" @if($outcome === 'QUEUE_ABANDONED')selected@endif>排队放弃（QUEUE_ABANDONED）</mdui-menu-item>
                <mdui-menu-item value="ILLEGAL_NO_SESSION" @if($outcome === 'ILLEGAL_NO_SESSION')selected@endif>不合法请求（缺 session-id）</mdui-menu-item>
            </mdui-select>
        </div>
        <div>
            <label class="muted" style="display:block;font-size:12px;margin-bottom:4px;">模型</label>
            <mdui-select name="model" variant="outlined">
                <mdui-menu-item value="" @if($model === '' || $model === null)selected@endif>全部模型</mdui-menu-item>
                @if(!empty($modelOptions))
                @foreach($modelOptions as $mo)
                <mdui-menu-item value="{{ $mo }}" @if($model === $mo)selected@endif>{{ $mo }}</mdui-menu-item>
                @endforeach
                @endif
            </mdui-select>
        </div>
        <mdui-button type="submit" variant="filled">查询</mdui-button>
        <a class="md-btn md-btn--tonal" href="/admin/usage">重置</a>
    </form>
</div>

{{-- 按 API Key 聚合的流水表（参考站明细表的 Key 维度入口） --}}
<div class="md-card">
    <div class="md-card-header">
        <h2 class="md-card-title">按 API Key 聚合</h2>
        <span class="muted" style="font-size:12px;">点击「查看明细」看该 Key 的逐条请求</span>
    </div>
    <div class="md-table-wrap">
        <table class="md-table">
            <thead>
            <tr>
                <th>API Key</th>
                <th>归属</th>
                <th>调用总数</th>
                <th>成功</th>
                <th>失败</th>
                <th>超时</th>
                <th>总 Token</th>
                <th>输入 / 输出</th>
                <th>费用</th>
                <th>平均耗时</th>
                <th>最近调用</th>
                <th style="text-align:right">操作</th>
            </tr>
            </thead>
            <tbody>
            @if(empty($byKey))
            <tr><td colspan="12" style="text-align:center;padding:40px 0;color:var(--md-on-surface-variant)">
                暂无 API Key。
            </td></tr>
            @else
            @foreach($byKey as $kid => $u)
            <tr>
                <td>
                    {{-- W247：KeyUsage 是 public 字段的普通 POJO，jaravel 模板点语法（$u.label）
                         解析不到字段会打印对象 toString（用户实拍 "UsageLogService$KeyUsage@..."）；
                         改箭头语法走反射字段读取（同文件 $u->totalTokensM() 已在用，口径一致） --}}
                    {{ $u->label }}<br>
                    <span class="mono muted" style="font-size:11px">{{ $u->keyPrefix }}…</span>
                    @if($u->enabled === false)<span class="md-chip md-chip--warn">已停用</span>@endif
                </td>
                <td>
                    @if($u->ownerName)
                    {{ $u->ownerName }}
                    @else
                    <span class="muted">—</span>
                    @endif
                </td>
                <td class="mono">{{ $u->total }}</td>
                <td class="mono">{{ $u->success }}</td>
                <td class="mono">{{ $u->failure }}</td>
                <td class="mono">{{ $u->timeout }}</td>
                <td class="mono">{{ sprintf('%.2f', $u->totalTokensM()) }} M</td>
                <td class="mono">{{ sprintf('%.2f', $u->promptTokensM()) }} M / {{ sprintf('%.2f', $u->completionTokensM()) }} M</td>
                <td class="mono">
                    @if($u->priced){{ sprintf('%.4f', $u->cost) }}@else<span class="muted">未定价</span>@endif
                </td>
                <td class="mono">{{ $u->avgExecMillis }} ms</td>
                <td class="mono" style="font-size:11px">{{ $u->lastUsedAt ?: '—' }}</td>
                <td style="text-align:right">
                    <a class="md-btn md-btn--tonal" style="font-size:12px;padding:4px 10px;"
                       href="/admin/usage?key={{ $kid }}&outcome={{ $outcomeQ }}&model={{ $modelQ }}">查看明细</a>
                </td>
            </tr>
            @endforeach
            @endif
            </tbody>
        </table>
    </div>
</div>

{{-- 逐条请求明细（参考站明细表）：当前筛选/选中 Key 下的分页列表 --}}
<div class="md-card">
    <div class="md-card-header">
        <h2 class="md-card-title">
            @if($selectedKey)
            请求明细 · {{ $selectedKey->label }}
            @else
            请求明细（全部 Key）
            @endif
            <span class="muted" style="font-size:12px;font-weight:normal;">共 {{ $detail->total() }} 条 · 第 {{ $detail->page() }} / {{ $detail->pages() }} 页</span>
        </h2>
        @if($selectedKey)
        <a class="md-btn md-btn--tonal" href="/admin/usage?outcome={{ $outcomeQ }}&model={{ $modelQ }}">返回全部 Key</a>
        @endif
    </div>
    <div class="md-table-wrap">
        <table class="md-table">
            <thead>
            <tr>
                <th>时间</th>
                <th>API Key</th>
                <th>模型</th>
                <th>状态</th>
                <th>用量（输入 / 输出 token）</th>
                <th>耗时</th>
                <th>费用</th>
                <th>来源 IP</th>
            </tr>
            </thead>
            <tbody>
            @if(empty($detail->rows()))
            <tr><td colspan="8" style="text-align:center;padding:40px 0;color:var(--md-on-surface-variant)">
                暂无记录。
            </td></tr>
            @else
            @foreach($detail->rows() as $row)
            <tr>
                <td class="mono" style="font-size:11px">{{ $row->getCreatedAt() }}</td>
                <td>
                    @php $rowKey = $byKey[$row->getApiKeyId()] ?? null; @endphp
                    {{ $rowKey ? $rowKey->label : ($row->getApiKeyId() ? 'Key#' . $row->getApiKeyId() : '(无 Key)') }}
                </td>
                <td class="mono">{{ $row->getModel() ?: '—' }}</td>
                <td>
                    @if($row->getOutcome() === 'ADMITTED' && $row->getHttpStatus() >= 200 && $row->getHttpStatus() < 300)
                    <span class="md-chip md-chip--neutral">成功 {{ $row->getHttpStatus() }}</span>
                    @elseif($row->getOutcome() === 'REJECTED')
                    <span class="md-chip md-chip--warn">拒绝 {{ $row->getHttpStatus() }}</span>
                    @else
                    <span class="md-chip md-chip--warn">{{ $row->getOutcome() }}{{ $row->getHttpStatus() ? ' ' . $row->getHttpStatus() : '' }}</span>
                    @endif
                </td>
                <td class="mono">{{ $row->getPromptTokens() }} / {{ $row->getCompletionTokens() }}</td>
                <td class="mono">
                    @if($row->getExecMillis() !== null){{ $row->getExecMillis() }} ms@else—@endif
                </td>
                <td class="mono">{{ $row->getCost() !== null ? sprintf('%.4f', $row->getCost()) : '—' }}</td>
                <td class="mono" style="font-size:11px">{{ $row->getClientIp() ?: '—' }}</td>
            </tr>
            @endforeach
            @endif
            </tbody>
        </table>
    </div>
    @if($detail->pages() > 1)
    <div style="display:flex;gap:8px;justify-content:flex-end;margin-top:12px;">
        @if($detail->page() > 1)
        <a class="md-btn md-btn--tonal" href="/admin/usage?key={{ $keyQ }}&outcome={{ $outcomeQ }}&model={{ $modelQ }}&page={{ $detail->page() - 1 }}">上一页</a>
        @endif
        <span class="muted" style="align-self:center;font-size:12px;">{{ $detail->page() }} / {{ $detail->pages() }}</span>
        @if($detail->page() < $detail->pages())
        <a class="md-btn md-btn--tonal" href="/admin/usage?key={{ $keyQ }}&outcome={{ $outcomeQ }}&model={{ $modelQ }}&page={{ $detail->page() + 1 }}">下一页</a>
        @endif
    </div>
    @endif
    <p class="muted" style="margin:12px 0 0;font-size:12px;">
        数据保留 {{ $retentionDays }} 天，导出文件同样只含保留窗口内的记录。
    </p>
</div>
@endsection
