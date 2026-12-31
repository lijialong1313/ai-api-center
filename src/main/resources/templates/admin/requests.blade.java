@extends('admin.layout')

@section('title', '访问申请')

@section('content')
@if(!empty($message))
<div class="md-banner md-banner--info">
    <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm1 15h-2v-6h2v6zm0-8h-2V7h2v2z"/></svg>
    <div>{{ $message }}</div>
</div>
@endif

<div class="md-card">
    <div class="md-card-header">
        <h2 class="md-card-title">待审批（{{ count($pending) }}）</h2>
    </div>
    @if(empty($pending))
    <div class="md-empty">
        <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm-2 15l-5-5 1.41-1.41L10 14.17l7.59-7.59L19 8l-9 9z"/></svg>
        <div class="md-empty-title">暂无待审批申请</div>
        <div class="md-empty-sub">用户提交「选模型 + 填用途」后会出现在这里</div>
    </div>
    @else
    <div class="md-table-wrap" style="box-shadow: none; margin-bottom: 0;">
        <table class="md-table">
            <thead>
            <tr>
                <th>#</th><th>用户</th><th>模型</th><th>用途</th><th>提交时间</th><th>操作</th>
            </tr>
            </thead>
            <tbody>
            @foreach($pending as $req)
            <tr>
                <td class="mono">{{ $req->getId() }}</td>
                <td>{{ $req->getUserId() }}</td>
                <td><span class="md-chip md-chip--primary">{{ $req->getModel() }}</span></td>
                <td>{{ $req->getPurpose() ?: '—' }}</td>
                <td class="muted">{{ $req->getCreatedAt() }}</td>
                <td class="md-cell-actions">
                    <form method="post" action="/admin/requests/approve" style="display:inline;">
                        <input type="hidden" name="id" value="{{ $req->getId() }}">
                        <mdui-button type="submit" variant="tonal">批准</mdui-button>
                    </form>
                    <form method="post" action="/admin/requests/reject" style="display:inline;">
                        <input type="hidden" name="id" value="{{ $req->getId() }}">
                        <input type="hidden" name="reviewNote" value="管理员驳回">
                        <mdui-button type="submit" variant="text" style="color:var(--md-error);">驳回</mdui-button>
                    </form>
                </td>
            </tr>
            @endforeach
            </tbody>
        </table>
    </div>
    @endif
</div>

<div class="md-card">
    <div class="md-card-header">
        <h2 class="md-card-title">全部申请（{{ count($all) }}）</h2>
    </div>
    @if(empty($all))
    <p class="muted" style="margin:0;">暂无申请记录。</p>
    @else
    <div class="md-table-wrap" style="box-shadow: none; margin-bottom: 0;">
        <table class="md-table">
            <thead>
            <tr><th>#</th><th>用户</th><th>模型</th><th>用途</th><th>状态</th><th>审批时间</th><th>备注</th></tr>
            </thead>
            <tbody>
            @foreach($all as $req)
            <tr>
                <td class="mono">{{ $req->getId() }}</td>
                <td>{{ $req->getUserId() }}</td>
                <td>{{ $req->getModel() }}</td>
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
                <td class="muted">{{ $req->getReviewedAt() ?: '—' }}</td>
                <td class="muted">{{ $req->getReviewNote() ?: '—' }}</td>
            </tr>
            @endforeach
            </tbody>
        </table>
    </div>
    @endif
</div>
@endsection
