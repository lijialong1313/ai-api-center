@extends('admin.layout')

@section('title', '我的申请')

@section('content')
@if(!empty($message))
<div class="md-banner md-banner--info">
    <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm1 15h-2v-6h2v6zm0-8h-2V7h2v2z"/></svg>
    <div>{{ $message }}</div>
</div>
@endif

{{-- ============ ⓪ 可用模型与上下文（只读，与 /v1/models 同口径） ============ --}}
<div class="md-card">
    <div class="md-card-header">
        <div>
            <h2 class="md-card-title">可用模型与上下文</h2>
            <div class="md-hint" style="margin-top:4px">以下为你当前可用的模型与上下文上限，仅供查看；配置由管理端统一维护。</div>
        </div>
        <span class="md-chip md-chip--neutral">共 {{ $visibleModelTotal }} 个</span>
    </div>
    @if(empty($visibleModels))
    <div class="md-empty">
        <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M19 3h-1V1h-2v2H8V1H6v2H5c-1.11 0-1.99.9-1.99 2L3 19c0 1.1.89 2 2 2h14c1.1 0 2-.9 2-2V5c0-1.1-.9-2-2-2zm0 16H5V8h14v11z"/></svg>
        <div class="md-empty-title">暂无可用模型</div>
        <div class="md-empty-sub">提交申请并通过审批，或联系管理员开通后即可查看</div>
    </div>
    @else
    <div class="md-table-wrap" style="box-shadow: none; margin-bottom: 0;">
        <table class="md-table">
            <thead>
            <tr>
                <th>可用模型</th>
                <th>上下文</th>
            </tr>
            </thead>
            <tbody>
            @foreach($visibleModels as $vm)
            <tr>
                <td><span class="md-chip md-chip--primary">{{ $vm['model'] }}</span></td>
                <td>{{ $vm['context'] }}</td>
            </tr>
            @endforeach
            </tbody>
        </table>
    </div>
    @endif
</div>

{{-- ============ ① 申请新模型 ============ --}}
<div class="md-card">
    <div class="md-card-header">
        <div>
            <h2 class="md-card-title">申请使用模型</h2>
            <div class="md-hint" style="margin-top:4px">选择要使用的模型并说明用途，提交后等待管理员审批。审批通过会自动为你分配专属 API Key。</div>
        </div>
        @if($pendingCount > 0)
        <span class="md-chip md-chip--warn">待审批 {{ $pendingCount }}</span>
        @endif
    </div>
    <form method="post" action="/portal/request" style="display:flex;align-items:flex-end;gap:12px;flex-wrap:wrap">
        <div class="md-field" style="flex:1;min-width:200px;margin-bottom:0">
            <label for="modelSelect">模型</label>
            <select class="md-select" id="modelSelect" name="model" required>
                <option value="" disabled selected>请选择模型</option>
                @if(!empty($models))
                    @foreach($models as $m)
                    <option value="{{ $m }}">{{ $m }}</option>
                    @endforeach
                @else
                    <option value="" disabled>暂无可申请的模型（请联系管理员）</option>
                @endif
            </select>
            <div class="md-hint">下拉为空表示暂无可用模型</div>
        </div>
        <div class="md-field" style="flex:2;min-width:240px;margin-bottom:0">
            <label for="purposeInput">用途说明</label>
            <input class="md-input" type="text" id="purposeInput" name="purpose" placeholder="例如：备课答疑、论文润色、代码辅助" maxlength="500">
            <div class="md-hint">选填，帮助管理员判断是否批准</div>
        </div>
        <button type="submit" class="md-btn" @if(empty($models))disabled @endif>
            <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M2.01 21L23 12 2.01 3 2 10l15 2-15 2z"/></svg>
            提交申请
        </button>
    </form>
</div>

{{-- ============ ② 我的申请记录 ============ --}}
<div class="md-card">
    <div class="md-card-header">
        <h2 class="md-card-title">我的申请（{{ $requestTotal }}）</h2>
        @if($approvedCount > 0)
        <span class="md-chip md-chip--ok">已批准 {{ $approvedCount }}</span>
        @endif
    </div>
    @if(empty($requests))
    <div class="md-empty">
        <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M19 3h-1V1h-2v2H8V1H6v2H5c-1.11 0-1.99.9-1.99 2L3 19c0 1.1.89 2 2 2h14c1.1 0 2-.9 2-2V5c0-1.1-.9-2-2-2zm0 16H5V8h14v11zM7 10h5v5H7z"/></svg>
        <div class="md-empty-title">还没有提交过申请</div>
        <div class="md-empty-sub">在上方选择模型并填写用途即可提交</div>
    </div>
    @else
    <div class="md-table-wrap" style="box-shadow: none; margin-bottom: 0;">
        <table class="md-table">
            <thead>
            <tr>
                <th>#</th><th>模型</th><th>用途</th><th>状态</th><th>提交时间</th><th>审批意见</th>
            </tr>
            </thead>
            <tbody>
            @foreach($requests as $req)
            <tr>
                <td class="mono">{{ $req->getId() }}</td>
                <td><span class="md-chip md-chip--primary">{{ $req->getModel() }}</span></td>
                <td>{{ $req->getPurpose() ?: '—' }}</td>
                <td>
                    @if($req->getStatus() == 'APPROVED')
                    <span class="md-chip md-chip--ok">已批准</span>
                    @elseif($req->getStatus() == 'REJECTED')
                    <span class="md-chip md-chip--error">已驳回</span>
                    @else
                    <span class="md-chip md-chip--warn">待审批</span>
                    @endif
                </td>
                <td class="muted">{{ $req->getCreatedAt() }}</td>
                <td class="muted">{{ $req->getReviewNote() ?: '—' }}</td>
            </tr>
            @endforeach
            </tbody>
        </table>
    </div>
    @endif
</div>

{{-- ============ ③ 我的 API Key（已批准才有） ============ --}}
<div class="md-card">
    <div class="md-card-header">
@*
 * W216 P3-11 取舍说明：门户页把 API Key 明文（data-full）直接输出进 HTML 是<b>既有设计</b>——
 * 用户需要「一键复制完整 Key」，而服务端只存 key_hash（ApiKey.getKeyHash），无法事后还原明文，
 * 因此明文必须在分配时给到用户。这里的折中是：页面默认只显示 maskedKeyValue()（打码），
 * 明文藏在 data-full 属性里、靠前端「复制」按钮取用，不在正文直接展开。
 * 真正的防护靠：① 门户页要求登录（me），Key 只属于本人；② Key 明文不进服务端日志。
 * 若后续要更严格，可改为「分配时一次性展示明文」或「按需重新签发」，但那会改变现有交互。
*@
    <div>
        <h2 class="md-card-title">我的 API Key（{{ $keyTotal }}）</h2>
            <div class="md-hint" style="margin-top:4px">申请批准后管理员会为你分配专属 Key。客户端把 baseURL 指向本服务，带上这个 Key 即可调用。</div>
        </div>
    </div>
    @if(empty($keys))
    <div class="md-empty">
        <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12.65 10C11.83 7.67 9.61 6 7 6c-3.31 0-6 2.69-6 6s2.69 6 6 6c2.61 0 4.83-1.67 5.65-4H17v4h4v-4h2v-4H12.65zM7 14c-1.1 0-2-.9-2-2s.9-2 2-2 2 .9 2 2-.9 2-2 2z"/></svg>
        <div class="md-empty-title">还没有可用的 Key</div>
        <div class="md-empty-sub">提交申请并通过审批后，专属 Key 会出现在这里</div>
    </div>
    @else
    @foreach($keys as $key)
    <div style="display:flex;align-items:center;gap:12px;padding:12px 0;border-bottom:1px solid var(--md-outline-variant);flex-wrap:wrap">
        <span class="md-chip md-chip--primary">{{ $key->getLabel() ?: ('模型 ' . $key->getId()) }}</span>
        <span class="mono" id="myKey-{{ $key->getId() }}"
              data-full="{{ $key->getKeyValue() }}"
              style="word-break:break-all">{{ $key->maskedKeyValue() }}</span>
        <button type="button" class="md-btn md-btn--sm md-btn--tonal" onclick="mdCopy(document.getElementById('myKey-{{ $key->getId() }}').dataset.full)">
            <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M16 1H4c-1.1 0-2 .9-2 2v14h2V3h12V1zm3 4H8c-1.1 0-2 .9-2 2v14c0 1.1.9 2 2 2h11c1.1 0 2-.9 2-2V7c0-1.1-.9-2-2-2zm0 16H8V7h11v14z"/></svg>
            复制
        </button>
    </div>
    @endforeach
    <div class="md-hint" style="margin-top:12px">
        接入方式：客户端 baseURL 指向本服务（形如 <span class="mono">http(s)://你的服务器:端口/v1</span>），
        请求头带 <span class="mono">Authorization: Bearer 你的Key</span>。详细文档见仓库根目录 <span class="mono">API.md</span>。
    </div>
    @endif
</div>
@endsection
