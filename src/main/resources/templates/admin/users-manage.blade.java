@extends('admin.layout')

@section('title', '用户与权重')

@section('content')
@if(!empty($message))
<div class="md-banner md-banner--info">
    <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm1 15h-2v-6h2v6zm0-8h-2V7h2v2z"/></svg>
    <div>{{ $message }}</div>
</div>
@endif

<div class="md-card">
    <div class="md-card-header">
        <h2 class="md-card-title">全部账号（{{ $userTotal }}）</h2>
    </div>
    <div class="md-banner md-banner--info" style="margin-bottom: 12px;">
        <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm1 15h-2v-6h2v6zm0-8h-2V7h2v2z"/></svg>
        <div>需求 8：有效权重 = 用户权重 + Key 权重（各 0-9 钳制）。weight=0 表示「无额外份额」而非停用——停用由 Key 的启用开关独占。用户侧任何页面不渲染权重。</div>
    </div>
    <div class="md-table-wrap" style="box-shadow: none; margin-bottom: 0;">
        <table class="md-table">
            <thead>
            <tr><th>#</th><th>学工号</th><th>姓名</th><th>学院</th><th>角色</th><th>状态</th><th>权重</th><th>最近登录</th><th>操作</th></tr>
            </thead>
            <tbody>
            @foreach($users as $u)
            <tr>
                {{-- $users 是 UserAdminService.UserBrief（Java record）。jblade 的 -> 语法走
                     getProperty()：先试 getXxx()/isXxx() 再试同名字段。record 字段 private，
                     故 UserBrief 已补标准 JavaBean getter；这里必须用 $u->getId() 形式，
                     点号 $u.id() 会被当成未注册函数调用，整页 500。 --}}
                <td class="mono">{{ $u->getId() }}</td>
                <td class="mono">{{ $u->getStaffNo() }}</td>
                <td>{{ $u->getName() }}</td>
                <td>{{ $u->getCollege() ?: '—' }}</td>
                <td><span class="md-chip {{ $u->getRole() == 'admin' ? 'md-chip--primary' : 'md-chip--neutral' }}">{{ $u->getRole() ?: 'user' }}</span></td>
                <td>
                    @if($u->getEnabled())
                    <span class="md-chip md-chip--ok">启用</span>
                    @else
                    <span class="md-chip md-chip--error">停用</span>
                    @endif
                </td>
                <td class="mono">{{ $u->getWeight() }}</td>
                <td class="muted">{{ $u->getLastLoginAt() ?: '—' }}</td>
                <td class="md-cell-actions">
                    <form method="post" action="/admin/users-manage/weight" style="display:inline-flex; align-items:center; gap:6px;">
                        <input type="hidden" name="id" value="{{ $u->getId() }}">
                        <input type="number" name="weight" min="0" max="9" value="{{ $u->getWeight() }}" class="md-input" style="width:64px; padding:6px 8px;">
                        <button type="submit" class="md-btn md-btn--sm md-btn--tonal">保存</button>
                    </form>
                </td>
            </tr>
            @endforeach
            </tbody>
        </table>
    </div>
</div>
@endsection
