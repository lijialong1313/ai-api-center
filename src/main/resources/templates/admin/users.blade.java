@extends('admin.layout')

@section('title', '管理员账号')

@section('content')
@if(isset($message) && $message != null)
<div class="md-banner md-banner--info">
    <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm1 15h-2v-6h2v6zm0-8h-2V7h2v2z"/></svg>
    <div>{{ $message }}</div>
</div>
@endif

<div class="md-card">
    <div class="md-card-header">
        <div>
            <h2 class="md-card-title">管理员账号</h2>
            <div class="md-hint" style="margin-top:4px">用户经统一身份认证登录，本系统不存储密码；预先授权学工号后，首次登录自动开通账号。</div>
        </div>
        <button type="button" class="md-btn" onclick="mdToggleDialog('createUserDialog')">
            <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M19 13h-6v6h-2v-6H5v-2h6V5h2v6h6v2z"/></svg>
            添加账号
        </button>
    </div>
</div>

<div class="md-stats">
    <div class="md-stat-card">
        <div class="n">{{ $adminTotal }}</div>
        <div class="l">管理员（启用中）</div>
    </div>
    <div class="md-stat-card">
        <div class="n">{{ $userTotal }}</div>
        <div class="l">账号总数</div>
    </div>
</div>

@if($userTotal > 0)
<div class="md-table-wrap">
    <table class="md-table">
        <thead>
        <tr>
            <th>学工号</th>
            <th>姓名</th>
            <th>角色</th>
            <th>状态</th>
            <th>最近登录</th>
            <th style="text-align:right">操作</th>
        </tr>
        </thead>
        <tbody>
        @foreach($users as $u)
        <tr>
            <td>
                <span class="mono">{{ $u->getStaffNo() }}</span>
                @if($u->getId() == $user->getId())
                <br><span class="md-chip md-chip--neutral" style="margin-top:4px">当前登录</span>
                @endif
            </td>
            <td>
                {{ $u->getName() }}
                @if($u->getCollege() != null)
                <br><span class="muted" style="font-size:12px">{{ $u->getCollege() }}</span>
                @endif
            </td>
            <td>
                @if('admin' == $u->getRole())
                <span class="md-chip md-chip--ok">管理员</span>
                @else
                <span class="md-chip md-chip--neutral">普通用户</span>
                @endif
            </td>
            <td>
                {{-- 服务端 toggle-enabled 是「翻转」语义：复选框只反映当前状态，翻转由服务端完成 --}}
                <form method="post" action="/admin/users/toggle-enabled">
                    <input type="hidden" name="id" value="{{ $u->getId() }}">
                    <label class="md-switch" title="{{ $u->getEnabled() ? '点击停用' : '点击启用' }}">
                        <input type="checkbox" @if($u->getEnabled())checked@endif onchange="this.form.submit()">
                        <span class="md-switch-track"></span>
                    </label>
                </form>
            </td>
            <td class="muted">{{ $u->getLastLoginAt() == null ? '从未' : $u->getLastLoginAt() }}</td>
            <td>
                <div class="md-cell-actions">
                    <button type="button" class="md-icon-btn md-icon-btn--sm" title="编辑" aria-label="编辑账号"
                            onclick="mdToggleDialog('editUserDialog-{{ $u->getId() }}')">
                        <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M3 17.25V21h3.75L17.81 9.94l-3.75-3.75L3 17.25zM20.71 7.04c.39-.39.39-1.02 0-1.41l-2.34-2.34c-.39-.39-1.02-.39-1.41 0l-1.83 1.83 3.75 3.75 1.83-1.83z"/></svg>
                    </button>
                    <form method="post" action="/admin/users/toggle-role">
                        <input type="hidden" name="id" value="{{ $u->getId() }}">
                        <button type="submit" class="md-icon-btn md-icon-btn--sm"
                                title="@if('admin' == $u->getRole())降为普通用户@else升为管理员@endif"
                                aria-label="@if('admin' == $u->getRole())降为普通用户@else升为管理员@endif">
                            @if('admin' == $u->getRole())
                            <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 12c2.21 0 4-1.79 4-4s-1.79-4-4-4-4 1.79-4 4 1.79 4 4 4zm0 2c-2.67 0-8 1.34-8 4v2h16v-2c0-2.66-5.33-4-8-4z"/></svg>
                            @else
                            <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm-2 15l-5-5 1.41-1.41L10 14.17l7.59-7.59L19 8l-9 9z"/></svg>
                            @endif
                        </button>
                    </form>
                    <form method="post" action="/admin/users/delete" id="delUserForm-{{ $u->getId() }}">
                        <input type="hidden" name="id" value="{{ $u->getId() }}">
                        <button type="button" class="md-icon-btn md-icon-btn--sm md-icon-btn--danger" title="删除" aria-label="删除账号"
                                onclick="mdConfirm('删除后该账号下次登录需重新授权。确定删除？').then(function (ok) { if (ok) document.getElementById('delUserForm-{{ $u->getId() }}').submit(); })">
                            <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M6 19c0 1.1.9 2 2 2h8c1.1 0 2-.9 2-2V7H6v12zM19 4h-3.5l-1-1h-5l-1 1H5v2h14V4z"/></svg>
                        </button>
                    </form>
                </div>
            </td>
        </tr>
        @endforeach
        </tbody>
    </table>
</div>
<p class="md-hint" style="margin:-8px 0 20px">最后一个可用管理员不允许删除；停用立即生效。</p>
@else
<div class="md-empty">
    <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M16 11c1.66 0 2.99-1.34 2.99-3S17.66 5 16 5c-1.66 0-3 1.34-3 3s1.34 3 3 3zm-8 0c1.66 0 2.99-1.34 2.99-3S9.66 5 8 5C6.34 5 5 6.34 5 8s1.34 3 3 3zm0 2c-2.33 0-7 1.17-7 3.5V19h14v-2.5c0-2.33-4.67-3.5-7-3.5zm8 0c-.29 0-.62.02-.97.05 1.16.84 1.97 1.97 1.97 3.45V19h6v-2.5c0-2.33-4.67-3.5-7-3.5z"/></svg>
    <div class="md-empty-title">还没有任何账号</div>
    <div class="md-empty-sub">用户首次通过统一身份认证登录时会自动创建；也可预先授权学工号。</div>
    <div style="margin-top:16px">
        <button type="button" class="md-btn" onclick="mdToggleDialog('createUserDialog')">
            <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M19 13h-6v6h-2v-6H5v-2h6V5h2v6h6v2z"/></svg>
            添加账号
        </button>
    </div>
</div>
@endif

{{-- 新建对话框 --}}
<div class="md-dialog-overlay" id="createUserDialog">
    <div class="md-dialog" role="dialog" aria-modal="true">
        <div class="md-dialog-title">添加账号</div>
        <form method="post" action="/admin/users">
            <div class="md-dialog-body" style="margin-bottom:0">
                <div class="md-field--grid">
                    <div class="md-field">
                        <label>学工号</label>
                        <mdui-text-field label="学工号" name="staffNo" placeholder="例如：2023001" required variant="outlined"></mdui-text-field>
                        <div class="md-hint">与统一身份认证系统一致的学工号</div>
                    </div>
                    <div class="md-field">
                        <label>姓名</label>
                        <mdui-text-field label="姓名" name="name" placeholder="张三" variant="outlined"></mdui-text-field>
                        <div class="md-hint">可留空，首次登录自动从认证系统补全</div>
                    </div>
                    <div class="md-field md-field--full">
                        <label>角色</label>
                        <mdui-select name="role" variant="outlined">
                            <mdui-menu-item value="admin">管理员</mdui-menu-item>
                            <mdui-menu-item value="user" selected>普通用户</mdui-menu-item>
                        </mdui-select>
                    </div>
                </div>
            </div>
            <div class="md-dialog-actions">
                <mdui-button variant="text" onclick="mdToggleDialog('createUserDialog')">取消</mdui-button>
                <mdui-button type="submit" variant="filled">创建</mdui-button>
            </div>
        </form>
    </div>
</div>

{{-- 每行编辑对话框（学工号不可改，仅展示） --}}
@foreach($users as $u)
<div class="md-dialog-overlay" id="editUserDialog-{{ $u->getId() }}">
    <div class="md-dialog" role="dialog" aria-modal="true">
        <div class="md-dialog-title">编辑账号</div>
        <form method="post" action="/admin/users/update">
            <input type="hidden" name="id" value="{{ $u->getId() }}">
            <div class="md-dialog-body" style="margin-bottom:0">
                <div class="md-field--grid">
                    <div class="md-field">
                        <label>学工号</label>
                        <mdui-text-field label="学工号" value="{{ $u->getStaffNo() }}" disabled variant="outlined"></mdui-text-field>
                        <div class="md-hint">创建后不可修改</div>
                    </div>
                    <div class="md-field">
                        <label>姓名</label>
                        <mdui-text-field label="姓名" name="name" value="{{ $u->getName() }}" placeholder="未设置" variant="outlined"></mdui-text-field>
                    </div>
                    <div class="md-field md-field--full">
                        <label>角色</label>
                        <mdui-select name="role" variant="outlined">
                            <mdui-menu-item value="admin" @if('admin' == $u->getRole())selected@endif>管理员</mdui-menu-item>
                            <mdui-menu-item value="user" @if('user' == $u->getRole())selected@endif>普通用户</mdui-menu-item>
                        </mdui-select>
                    </div>
                </div>
                <div class="md-hint" style="margin-top:4px">姓名与部门会在该用户下次登录时被统一身份认证返回的值覆盖（组织信息以认证系统为准）。</div>
            </div>
            <div class="md-dialog-actions">
                <mdui-button variant="text" onclick="mdToggleDialog('editUserDialog-{{ $u->getId() }}')">取消</mdui-button>
                <mdui-button type="submit" variant="filled">保存</mdui-button>
            </div>
        </form>
    </div>
</div>
@endforeach
@endsection
