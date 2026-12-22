@extends('admin.layout')

@section('title', 'GPU 后端管理')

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
            <h2 class="md-card-title">GPU 后端</h2>
            <div class="md-hint" style="margin-top:4px">vLLM 推理后端实例：容量=最大并行槽位（与 max_num_seqs 对齐）；健康检查探测 healthPath，404 时自动回退 /v1/models。</div>
        </div>
        <div style="display:flex;align-items:center;gap:10px">
            <span class="md-chip md-chip--neutral">共 {{ $backendTotal }} 个</span>
            <button type="button" class="md-btn" onclick="mdToggleDialog('createBackendDialog')">
                <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M19 13h-6v6h-2v-6H5v-2h6V5h2v6h6v2z"/></svg>
                添加后端
            </button>
        </div>
    </div>
</div>

@if($backendTotal > 0)
<div class="md-table-wrap">
    <table class="md-table">
        <thead>
        <tr>
            <th>名称</th>
            <th>地址</th>
            <th>容量</th>
            <th>等级门槛</th>
            <th>上游 Key</th>
            <th>状态</th>
            <th>健康</th>
            <th style="text-align:right">操作</th>
        </tr>
        </thead>
        <tbody>
        @foreach($backends as $backend)
        <tr>
            <td>
                {{ $backend->getName() }}<br>
                <span class="mono muted" style="font-size:11px">{{ $backend->getBackendId() }}</span>
            </td>
            <td>
                <span class="mono" style="font-size:12px;word-break:break-all">{{ $backend->getBaseUrl() }}</span><br>
                <span class="muted" style="font-size:11px">{{ $backend->resolvedHealthPath() }}</span>
            </td>
            <td><span class="md-chip">{{ $backend->getCapacity() }}</span></td>
            <td>
                @if($backend->getMinLevel() > 0)
                <span class="md-chip md-chip--warn">&ge; {{ $backend->getMinLevel() }}</span>
                @else
                <span class="md-chip md-chip--neutral">不限</span>
                @endif
            </td>
            <td>
                @if($backend->hasApiKey())
                <span class="mono" style="font-size:11px">{{ $backend->maskedApiKey() }}</span>
                @else
                <span class="muted" style="font-size:11px">—（透传客户端 Key）</span>
                @endif
            </td>
            <td>
                {{-- 服务端 toggle 是「翻转」语义：复选框只反映当前状态，翻转由服务端完成 --}}
                <form method="post" action="/admin/backends/toggle">
                    <input type="hidden" name="id" value="{{ $backend->getId() }}">
                    <label class="md-switch" title="{{ $backend->getEnabled() ? '点击禁用' : '点击启用' }}">
                        <input type="checkbox" @if($backend->getEnabled())checked@endif onchange="this.form.submit()">
                        <span class="md-switch-track"></span>
                    </label>
                </form>
            </td>
            <td>
                @if($backend->getLastHealthStatus() == 'HEALTHY')
                <span class="md-chip md-chip--ok">健康</span>
                @elseif($backend->getLastHealthStatus() == 'UNHEALTHY')
                <span class="md-chip md-chip--error">不健康</span>
                @else
                <span class="md-chip md-chip--neutral">未检测</span>
                @endif
                @if($backend->getLastCheckedAt() != null)
                <br><span class="muted" style="font-size:11px">{{ $backend->getLastCheckedAt() }}</span>
                @endif
            </td>
            <td>
                <div class="md-cell-actions">
                    <button type="button" class="md-icon-btn md-icon-btn--sm" title="编辑" aria-label="编辑后端"
                            onclick="mdToggleDialog('editBackendDialog-{{ $backend->getId() }}')">
                        <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M3 17.25V21h3.75L17.81 9.94l-3.75-3.75L3 17.25zM20.71 7.04c.39-.39.39-1.02 0-1.41l-2.34-2.34c-.39-.39-1.02-.39-1.41 0l-1.83 1.83 3.75 3.75 1.83-1.83z"/></svg>
                    </button>
                    <form method="post" action="/admin/backends/discover-models/{{ $backend->getId() }}" id="discoverForm-{{ $backend->getId() }}">
                        <button type="submit" class="md-icon-btn md-icon-btn--sm" title="获取模型（自动发现上游承载的模型并回填清单）" aria-label="获取模型">
                            <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 2a10 10 0 100 20 10 10 0 000-20zm0 18a8 8 0 110-16 8 8 0 010 16zm1-13h-2v4H7v2h4v4h2v-4h4v-2h-4V7z"/></svg>
                        </button>
                    </form>
                    {{-- 获取模型：AJAX 提交，成功后就地提示并刷新页面以显示回填的模型清单 --}}
                    <script>
                    (function () {
                        var f = document.getElementById('discoverForm-{{ $backend->getId() }}');
                        if (!f) return;
                        f.addEventListener('submit', function (e) {
                            e.preventDefault();
                            var btn = f.querySelector('button');
                            if (btn) { btn.disabled = true; btn.title = '发现中…'; }
                            fetch(f.action, { method: 'POST', headers: { 'Accept': 'application/json' } })
                                .then(function (r) { return r.json(); })
                                .then(function (j) {
                                    if (j && j.success) {
                                        alert('发现成功：' + (j.message || (j.models || []).join(', ')));
                                        location.reload();
                                    } else {
                                        alert('发现失败：' + ((j && j.message) || '未知错误'));
                                        if (btn) { btn.disabled = false; btn.title = '获取模型'; }
                                    }
                                })
                                .catch(function (err) {
                                    alert('发现失败：' + err);
                                    if (btn) { btn.disabled = false; btn.title = '获取模型'; }
                                });
                        });
                    })();
                    </script>
                    <form method="post" action="/admin/backends/health-check">
                        <input type="hidden" name="id" value="{{ $backend->getId() }}">
                        <button type="submit" class="md-icon-btn md-icon-btn--sm" title="立即健康检查" aria-label="立即健康检查">
                            <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm-2 15l-5-5 1.41-1.41L10 14.17l7.59-7.59L19 8l-9 9z"/></svg>
                        </button>
                    </form>
                    <form method="post" action="/admin/backends/delete" id="delBackendForm-{{ $backend->getId() }}">
                        <input type="hidden" name="id" value="{{ $backend->getId() }}">
                        <button type="button" class="md-icon-btn md-icon-btn--sm md-icon-btn--danger" title="删除" aria-label="删除后端"
                                onclick="mdConfirm('删除后新请求不再调度到该后端。确定删除？').then(function (ok) { if (ok) document.getElementById('delBackendForm-{{ $backend->getId() }}').submit(); })">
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
@else
<div class="md-empty">
    <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M20 13H4c-.55 0-1 .45-1 1v6c0 .55.45 1 1 1h16c.55 0 1-.45 1-1v-6c0-.55-.45-1-1-1zm-2 5H6v-2h12v2zM18 11H6c-.55 0-1-.45-1-1V4c0-.55.45-1 1-1h12c.55 0 1 .45 1 1v6c0 .55-.45 1-1 1zm-2-5H8v2h8V6z"/></svg>
    <div class="md-empty-title">还没有 GPU 后端</div>
    <div class="md-empty-sub">添加第一台 vLLM 推理后端，网关即可开始调度请求。</div>
    <div style="margin-top:16px">
        <button type="button" class="md-btn" onclick="mdToggleDialog('createBackendDialog')">
            <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M19 13h-6v6h-2v-6H5v-2h6V5h2v6h6v2z"/></svg>
            添加后端
        </button>
    </div>
</div>
@endif

{{-- 新建对话框 --}}
<div class="md-dialog-overlay" id="createBackendDialog">
    <div class="md-dialog" role="dialog" aria-modal="true">
        <div class="md-dialog-title">添加后端</div>
        <form method="post" action="/admin/backends">
            <div class="md-dialog-body" style="margin-bottom:0">
                <div class="md-field--grid">
                    <div class="md-field">
                        <label>名称</label>
                        <input class="md-input" type="text" name="name" placeholder="3090 双卡机" required>
                    </div>
                    <div class="md-field">
                        <label>后端标识</label>
                        <input class="md-input" type="text" name="backendId" placeholder="gpu-01">
                        <div class="md-hint">留空自动生成 gpu-xxxxxxxx</div>
                    </div>
                    <div class="md-field md-field--full">
                        <label>vLLM 地址（OpenAI 兼容端点）</label>
                        <input class="md-input" type="text" name="baseUrl" placeholder="http://10.0.0.8:8000" required>
                        <div class="md-hint">例 http://10.0.0.8:8000</div>
                    </div>
                    <div class="md-field">
                        <label>容量</label>
                        <input class="md-input" type="number" name="capacity" value="1" min="1" max="64">
                        <div class="md-hint">最大在途槽位；单并发后端（max_num_seqs=1）填 1</div>
                    </div>
                    <div class="md-field">
                        <label>健康路径</label>
                        <input class="md-input" type="text" name="healthPath" value="/health">
                    </div>
                    <div class="md-field">
                        <label>上游 API Key</label>
                        <input class="md-input" type="password" name="apiKey" placeholder="vLLM 的 Key">
                        <div class="md-hint">上游 vLLM API Key；留空透传客户端 Key</div>
                    </div>
                    <div class="md-field">
                        <label>主模型名</label>
                        <input class="md-input" type="text" name="defaultModel" placeholder="qwen3.8-27b-fast">
                        <div class="md-hint">可选</div>
                    </div>
                    <div class="md-field md-field--full">
                        <label>最低 Key 等级</label>
                        <input class="md-input" type="number" name="minLevel" value="0" min="0" max="99">
                        <div class="md-hint">仅服务等级 ≥ 该值的 Key</div>
                    </div>
                    <div class="md-field md-field--full">
                        <label>模型清单（models_json）</label>
                        <input class="md-input" type="text" name="models" placeholder='["qwen3.8-27b"]' value="">
                        <div class="md-hint">该后端承载的模型名（JSON 数组）；可在添加后用「获取模型」自动发现并回填</div>
                    </div>
                </div>
            </div>
            <div class="md-dialog-actions">
                <button type="button" class="md-btn md-btn--text" onclick="mdToggleDialog('createBackendDialog')">取消</button>
                <button type="submit" class="md-btn">添加</button>
            </div>
        </form>
    </div>
</div>

{{-- 每行编辑对话框（apiKey 留空保持不变；null 语义由服务端保证） --}}
@foreach($backends as $backend)
<div class="md-dialog-overlay" id="editBackendDialog-{{ $backend->getId() }}">
    <div class="md-dialog" role="dialog" aria-modal="true">
        <div class="md-dialog-title">编辑后端</div>
        <form method="post" action="/admin/backends/update">
            <input type="hidden" name="id" value="{{ $backend->getId() }}">
            <div class="md-dialog-body" style="margin-bottom:0">
                <div class="md-field--grid">
                    <div class="md-field">
                        <label>名称</label>
                        <input class="md-input" type="text" name="name" value="{{ $backend->getName() }}">
                    </div>
                    <div class="md-field">
                        <label>后端标识</label>
                        <input class="md-input" type="text" value="{{ $backend->getBackendId() }}" disabled>
                        <div class="md-hint">创建后不可修改</div>
                    </div>
                    <div class="md-field md-field--full">
                        <label>vLLM 地址（OpenAI 兼容端点）</label>
                        <input class="md-input" type="text" name="baseUrl" value="{{ $backend->getBaseUrl() }}">
                    </div>
                    <div class="md-field">
                        <label>容量</label>
                        <input class="md-input" type="number" name="capacity" value="{{ $backend->getCapacity() }}" min="1" max="64">
                        <div class="md-hint">最大在途槽位；单并发后端（max_num_seqs=1）填 1</div>
                    </div>
                    <div class="md-field">
                        <label>健康路径</label>
                        <input class="md-input" type="text" name="healthPath" value="{{ $backend->resolvedHealthPath() }}">
                    </div>
                    <div class="md-field">
                        <label>上游 API Key</label>
                        @if($backend->hasApiKey())
                        <div class="md-hint" style="margin:0 0 4px">当前已设置：<span class="mono">{{ $backend->maskedApiKey() }}</span></div>
                        @endif
                        <div style="display:flex;align-items:center;gap:6px">
                            <input class="md-input" type="password" name="apiKey" id="backendApiKey-{{ $backend->getId() }}"
                                   placeholder="@if($backend->hasApiKey())留空保持不变，输入新值覆盖@else未设置，可填入@endif" autocomplete="new-password" style="flex:1">
                            <button type="button" class="md-icon-btn md-icon-btn--sm" title="显示 / 隐藏" aria-label="显示或隐藏上游 API Key"
                                    onclick="mdToggleSecret('backendApiKey-{{ $backend->getId() }}', this)">
                                <svg class="md-eye-on" viewBox="0 0 24 24" aria-hidden="true"><path d="M12 4.5C7 4.5 2.73 7.61 1 12c1.73 4.39 6 7.5 11 7.5s9.27-3.11 11-7.5c-1.73-4.39-6-7.5-11-7.5zM12 17c-2.76 0-5-2.24-5-5s2.24-5 5-5 5 2.24 5 5-2.24 5-5 5zm0-8c-1.66 0-3 1.34-3 3s1.34 3 3 3 3-1.34 3-3-1.34-3-3-3z"/></svg>
                                <svg class="md-eye-off" viewBox="0 0 24 24" aria-hidden="true" style="display:none"><path d="M12 7c2.76 0 5 2.24 5 5 0 .65-.13 1.26-.36 1.83l2.92 2.92c1.51-1.26 2.7-2.89 3.43-4.75-1.73-4.39-6-7.5-11-7.5-1.4 0-2.74.25-3.98.7l2.16 2.16C10.74 7.13 11.35 7 12 7zM2 4.27l2.28 2.28.46.46C3.08 8.3 1.78 10.02 1 12c1.73 4.39 6 7.5 11 7.5 1.55 0 3.03-.3 4.38-.84l.42.42L19.73 22 21 20.73 3.27 3 2 4.27zM7.53 9.8l1.55 1.55c-.05.21-.08.43-.08.65 0 1.66 1.34 3 3 3 .22 0 .44-.03.65-.08l1.55 1.55c-.67.33-1.41.53-2.2.53-2.76 0-5-2.24-5-5 0-.79.2-1.53.53-2.2zm4.31-.78l3.15 3.15.02-.16c0-1.66-1.34-3-3-3l-.17.01z"/></svg>
                            </button>
                        </div>
                        <div class="md-hint">不修改请留空（留空提交=保持不变）；输入新值即覆盖；清空上游 Key 请删除该字段内容后提交（转发将透传客户端 Key）</div>
                    </div>
                    <div class="md-field">
                        <label>主模型名</label>
                        <input class="md-input" type="text" name="defaultModel" value="{{ $backend->getDefaultModel() }}">
                        <div class="md-hint">可选</div>
                    </div>
                    <div class="md-field md-field--full">
                        <label>最低 Key 等级</label>
                        <input class="md-input" type="number" name="minLevel" value="{{ $backend->getMinLevel() }}" min="0" max="99">
                        <div class="md-hint">仅服务等级 ≥ 该值的 Key</div>
                    </div>
                    <div class="md-field md-field--full">
                        <label>模型清单（models_json）</label>
                        <input class="md-input" type="text" name="models" value="{{ $backend->getModelsJson() }}" placeholder='["qwen3.8-27b"]'>
                        <div class="md-hint">该后端承载的模型名（JSON 数组）；点列表里的「获取模型」可自动发现并回填</div>
                    </div>
                </div>
            </div>
            <div class="md-dialog-actions">
                <button type="button" class="md-btn md-btn--text" onclick="mdToggleDialog('editBackendDialog-{{ $backend->getId() }}')">取消</button>
                <button type="submit" class="md-btn">保存</button>
            </div>
        </form>
    </div>
</div>
@endforeach
@endsection