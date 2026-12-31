@extends('admin.layout')

@section('title', 'GPU 后端管理')

@section('content')
@if(isset($message) && $message != null)
<div class="md-banner md-banner--info">
    <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm1 15h-2v-6h2v6zm0-8h-2V7h2v2z"/></svg>
    <div>{{ $message }}</div>
</div>
@endif

{{-- 服务商卡片式列表（2026-12-23 改版：表格改卡片，每个服务商一张卡） --}}
@if($backendTotal > 0)
<div class="md-backends-toolbar">
    <button type="button" class="md-btn md-btn--tonal md-btn--sm" onclick="mdToggleDialog('createBackendDialog')">＋ 添加后端</button>
</div>
<div class="md-card-stack">
@foreach($backends as $backend)
@php($models = $modelNames[$backend->getId()] ?? [])
<div class="md-card provider-card">
    <div class="md-card-header">
        <div>
            <h2 class="md-card-title">{{ $backend->getName() }}</h2>
            <div class="md-hint" style="margin-top:4px">
                <span class="mono">{{ $backend->getBackendId() }}</span>
                · {{ count($models) }} 个模型
                @if($backend->getLastHealthStatus() == 'HEALTHY')
                <span class="md-chip md-chip--ok">健康</span>
                @elseif($backend->getLastHealthStatus() == 'UNHEALTHY')
                <span class="md-chip md-chip--error">不健康</span>
                @else
                <span class="md-chip md-chip--neutral">未检测</span>
                @endif
                @if($backend->getEnabled())
                <span class="md-chip md-chip--primary">已启用</span>
                @else
                <span class="md-chip md-chip--neutral">已停用</span>
                @endif
            </div>
        </div>
        <div style="display:flex;align-items:center;gap:8px">
            {{-- 启停：服务端 toggle 是「翻转」语义 --}}
            <form method="post" action="/admin/backends/toggle">
                <input type="hidden" name="id" value="{{ $backend->getId() }}">
                <label class="md-switch" title="{{ $backend->getEnabled() ? '点击禁用' : '点击启用' }}">
                    <input type="checkbox" @if($backend->getEnabled())checked@endif onchange="this.form.submit()">
                    <span class="md-switch-track"></span>
                </label>
            </form>
            <form method="post" action="/admin/backends/health-check">
                <input type="hidden" name="id" value="{{ $backend->getId() }}">
                <button type="submit" class="md-icon-btn md-icon-btn--sm" title="立即健康检查" aria-label="立即健康检查">
                    <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm-2 15l-5-5 1.41-1.41L10 14.17l7.59-7.59L19 8l-9 9z"/></svg>
                </button>
            </form>
            <button type="button" class="md-btn md-btn--sm" title="只编辑服务商连接配置；模型请逐条用模型区的「＋ 添加模型 / 编辑模型」" aria-label="编辑服务商"
                    onclick="mdToggleDialog('editBackendDialog-{{ $backend->getId() }}')">✎ 编辑后端
                <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M3 17.25V21h3.75L17.81 9.94l-3.75-3.75L3 17.25zM20.71 7.04c.39-.39.39-1.02 0-1.41l-2.34-2.34c-.39-.39-1.02-.39-1.41 0l-1.83 1.83 3.75 3.75 1.83-1.83z"/></svg>
            </button>
        </div>
    </div>
    <div class="md-card-body">
        {{-- 连接方式（照参考图 01/02：名字 / API key 掩码+已保存删除 / 接口地址 / 协议 + 测试按钮） --}}
        <div class="provider-section-title">连接方式</div>
        <div class="provider-rows">
            <div class="provider-row">
                <label class="provider-label" for="backendName-{{ $backend->getId() }}">名字</label>
                <mdui-text-field id="backendName-{{ $backend->getId() }}" name="name" value="{{ $backend->getName() }}" form="backendForm-{{ $backend->getId() }}" variant="outlined"></mdui-text-field>
            </div>
            <div class="provider-row">
                <label class="provider-label" for="backendApiKey-{{ $backend->getId() }}">API key</label>
                <div style="display:flex;align-items:center;gap:8px;flex:1">
                    <div style="display:flex;align-items:center;gap:6px;flex:1">
                    <input class="md-input" type="password" name="apiKey" id="backendApiKey-{{ $backend->getId() }}"
                           placeholder="留空保持不变；删除请用右侧按钮" autocomplete="new-password" style="flex:1" form="backendForm-{{ $backend->getId() }}">
                        <button type="button" class="md-icon-btn md-icon-btn--sm" title="显示 / 隐藏" aria-label="显示或隐藏上游 API Key"
                                onclick="mdToggleSecret('backendApiKey-{{ $backend->getId() }}', this)">
                            <svg class="md-eye-on" viewBox="0 0 24 24" aria-hidden="true"><path d="M12 4.5C7 4.5 2.73 7.61 1 12c1.73 4.39 6 7.5 11 7.5s9.27-3.11 11-7.5c-1.73-4.39-6-7.5-11-7.5zM12 17c-2.76 0-5-2.24-5-5s2.24-5 5-5 5 2.24 5 5-2.24 5-5 5zm0-8c-1.66 0-3 1.34-3 3s1.34 3 3 3 3-1.34 3-3-1.34-3-3-3z"/></svg>
                            <svg class="md-eye-off" viewBox="0 0 24 24" aria-hidden="true" style="display:none"><path d="M12 7c2.76 0 5 2.24 5 5 0 .65-.13 1.26-.36 1.83l2.92 2.92c1.51-1.26 2.7-2.89 3.43-4.75-1.73-4.39-6-7.5-11-7.5-1.4 0-2.74.25-3.98.7l2.16 2.16C10.74 7.13 11.35 7 12 7zM2 4.27l2.28 2.28.46.46C3.08 8.3 1.78 10.02 1 12c1.73 4.39 6 7.5 11 7.5 1.55 0 3.03-.3 4.38-.84l.42.42L19.73 22 21 20.73 3.27 3 2 4.27zM7.53 9.8l1.55 1.55c-.05.21-.08.43-.08.65 0 1.66 1.34 3 3 3 .22 0 .44-.03.65-.08l1.55 1.55c-.67.33-1.41.53-2.2.53-2.76 0-5-2.24-5-5 0-.79.2-1.53.53-2.2zm4.31-.78l3.15 3.15.02-.16c0-1.66-1.34-3-3-3l-.17.01z"/></svg>
                        </button>
                    </div>
                    @if($backend->hasApiKey())
                    <span class="provider-saved">✓ 已保存</span>
                    <button type="button" class="md-btn md-btn--sm md-btn--danger"
                            onclick="mdConfirm('删除上游 API Key 后将透传客户端 Key。确定删除？','删除 API key').then(function(ok){ if(ok) document.getElementById('backendClearKey-{{ $backend->getId() }}').submit(); })">删除</button>
                    <form method="post" action="/admin/backends/update" id="backendClearKey-{{ $backend->getId() }}" style="display:none">
                        <input type="hidden" name="id" value="{{ $backend->getId() }}">
                        {{-- clearApiKey=1 触发控制器显式清空（apiKey 已不在 nullEmpty 例外里，
                             留空会被转 null=不改；清空只能靠这个显式标记） --}}
                        <input type="hidden" name="clearApiKey" value="1">
                    </form>
                    @endif
                </div>
            </div>
            <div class="provider-row">
                <label class="provider-label" for="backendUrl-{{ $backend->getId() }}">接口地址</label>
                <mdui-text-field id="backendUrl-{{ $backend->getId() }}" name="baseUrl" value="{{ $backend->getBaseUrl() }}" form="backendForm-{{ $backend->getId() }}" variant="outlined"></mdui-text-field>
            </div>
            <div class="provider-row">
                <label class="provider-label" for="backendProtocol-{{ $backend->getId() }}">协议</label>
                <mdui-select id="backendProtocol-{{ $backend->getId() }}" name="protocol" form="backendForm-{{ $backend->getId() }}" variant="outlined">
                    <mdui-menu-item value="">OpenAI Chat Completions</mdui-menu-item>
                    <mdui-menu-item value="OpenAI Responses" @if($backend->resolvedProtocol() == 'OpenAI Responses')selected@endif>OpenAI Responses</mdui-menu-item>
                    <mdui-menu-item value="Anthropic Messages" @if($backend->resolvedProtocol() == 'Anthropic Messages')selected@endif>Anthropic Messages</mdui-menu-item>
                    <mdui-menu-item value="Ollama" @if($backend->resolvedProtocol() == 'Ollama')selected@endif>Ollama</mdui-menu-item>
                </mdui-select>
            </div>
        </div>
        <div style="margin-top:8px">
            {{-- 卡片四输入（名字/apiKey/接口地址/协议）关联 backendForm-<id>，改了必须点这个才保存 --}}
            <button type="submit" class="md-btn md-btn--sm" form="backendForm-{{ $backend->getId() }}">保存连接</button>
            <button type="button" class="md-btn md-btn--tonal md-btn--sm" onclick="mdTestBackend({{ $backend->getId() }})">⚡ 测试</button>
            <button type="button" class="md-btn md-btn--tonal md-btn--sm" onclick="mdSmokeTestBackend({{ $backend->getId() }})">🧪 冒烟测试</button>
        </div>
        {{-- 隐藏的统一保存表单：名字 / apiKey / 接口地址 / 协议 / 主模型 --}}
        <form method="post" action="/admin/backends/update" id="backendForm-{{ $backend->getId() }}">
            <input type="hidden" name="id" value="{{ $backend->getId() }}">
            <input type="hidden" name="defaultModel" value="{{ $backend->getDefaultModel() }}">
            {{-- 模型清单（卡片式由「获取模型列表/移除」维护；此字段保留给手工编辑对话框） --}}
            <input type="hidden" name="models" value="{{ $backend->getModelsJson() }}">
        </form>
        {{-- 模型区（照参考图：模型 N + 获取模型列表 + 添加 + 模型条目行） --}}
        <div class="provider-section-title" style="margin-top:16px">
            模型 <span class="md-chip md-chip--neutral">{{ count($models) }}</span>
            <span style="flex:1"></span>
            {{-- 「获取模型列表」弹窗探测上游清单并追加；discover-models 保留为等价入口（测试/脚本用） --}}
            <button type="button" class="md-btn md-btn--sm" data-discover-url="/admin/backends/discover-models/{{ $backend->getId() }}" onclick="mdOpenFetchModels({{ $backend->getId() }}, this)">⟳ 获取模型列表</button>
            {{-- W178：逐条结构化「＋ 添加模型」弹窗（模型 ID 必填，字段逐条填写），不再用逗号内联输入 --}}
            <button type="button" class="md-btn md-btn--sm" onclick="mdToggleDialog('addModelDialog-{{ $backend->getId() }}')">＋ 添加模型</button>
            <span class="md-existing-models" data-existing="{{ $backend->getModelsJson() }}" hidden></span>
        </div>
        @if(empty($models))
        <div class="md-hint" style="padding:10px 0">该服务商还没有模型：点「获取模型列表」自动探测，或点「＋ 添加模型」逐条填写。</div>
        @else
        <div class="provider-models">
            @foreach($models as $modelName)
            @php($m = $modelConfig[$modelName] ?? null)
            @php($ctxLabel = $modelCtxLabels[$modelName] ?? null)
            <div class="provider-model-row">
                <span class="provider-model-name">{{ $modelName }}</span>
                <span style="flex:1"></span>
                @if($m != null)
                    @if($ctxLabel != null)
                    <span class="md-chip md-chip--neutral" title="上下文 {{ $m->getContextLength() }} token">{{ $ctxLabel }}</span>
                    @endif
                    @if($m->getMaxOutputTokens() != null)
                    <span class="md-chip md-chip--neutral">输出 {{ $m->getMaxOutputTokens() }}</span>
                    @endif
                    @if($m->getReasoningLevel() != null && strlen(trim($m->getReasoningLevel())) > 0 && $m->getReasoningLevel() != 'off')
                    <span class="md-chip md-chip--warn" title="推理档位 {{ $m->getReasoningLevel() }}">推理</span>
                    @endif
                    @if($m->getInputTypes() != null && strlen(trim($m->getInputTypes())) > 0)
                    <span class="md-chip md-chip--neutral" title="输入类型">{{ $m->getInputTypes() }}</span>
                    @endif
                    @if($m->getMinLevel() != null && $m->getMinLevel() > 0)
                    <span class="md-chip md-chip--neutral" title="最低 Key 等级 {{ $m->getMinLevel() }}">Lv{{ $m->getMinLevel() }}</span>
                    @endif
                    @if($m->getTierConcurrency() != null && $m->getTierConcurrency() > 0)
                    <span class="md-chip md-chip--primary" title="该上下文档位并发上限 {{ $m->getTierConcurrency() }}">并发 {{ $m->getTierConcurrency() }}</span>
                    @endif
                    @if($backend->getDefaultModel() != null && $backend->getDefaultModel() == $modelName)
                    <span class="md-chip md-chip--primary" title="该后端的主模型">默认</span>
                    @endif
                    <button type="button" class="md-icon-btn md-icon-btn--sm" title="编辑模型（结构化字段）" aria-label="编辑模型"
                            onclick="mdOpenEditModel({{ $backend->getId() }}, {{ $m->getId() }}, {{ json_encode($modelName) }}, this)"
                            data-model-id="{{ $m->getId() }}"
                            data-display="{{ $m->getDisplayName() }}"
                            data-context="{{ $m->getContextLength() != null ? $m->getContextLength() : '' }}"
                            data-maxout="{{ $m->getMaxOutputTokens() != null ? $m->getMaxOutputTokens() : '' }}"
                            data-mindle="{{ $m->getMinLevel() != null ? $m->getMinLevel() : '' }}"
                            data-tier="{{ $m->getTierConcurrency() != null ? $m->getTierConcurrency() : '' }}"
                            data-input="{{ $m->getInputTypes() }}"
                            data-reason="{{ $m->getReasoningLevel() }}">
                        <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M3 17.25V21h3.75L17.81 9.94l-3.75-3.75L3 17.25zM20.71 7.04c.39-.39.39-1.02 0-1.41l-2.34-2.34c-.39-.39-1.02-.39-1.41 0l-1.83 1.83 3.75 3.75 1.83-1.83z"/></svg>
                    </button>
                @else
                    <span class="md-chip md-chip--neutral">未注册</span>
                @endif
                <button type="button" class="md-icon-btn md-icon-btn--sm md-icon-btn--danger" title="从服务商移除" aria-label="从服务商移除模型"
                        onclick="mdConfirm('从该服务商的模型清单移除 {{ $modelName }}？已注册的模型记录不受影响。','移除模型').then(function(ok){ if(ok) mdRemoveModel({{ $backend->getId() }}, {{ json_encode($modelName) }}); })">
                    <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M6 19c0 1.1.9 2 2 2h8c1.1 0 2-.9 2-2V7H6v12zM19 4h-3.5l-1-1h-5l-1 1H5v2h14V4z"/></svg>
                </button>
            </div>
            @if($m != null)
            <div style="margin:4px 0 8px 22px">
                <button type="button" class="md-btn md-btn--sm md-btn--tonal" onclick="mdTestModel({{ $backend->getId() }}, {{ json_encode($m->getModelName()) }}, this)">⚡ 测试模型</button>
            </div>
            @endif
            @endforeach
        </div>
        @endif
        {{-- W199：模型档位与并发（backend_model_tiers），与后端连接面板分离 --}}
        @php($tiers = $backendTiers[$backend->getId()] ?? [])
        <div class="provider-section-title" style="margin-top:16px">
            模型档位与并发 <span class="md-chip md-chip--neutral">{{ count($tiers) }}</span>
            <span style="flex:1"></span>
            <button type="button" class="md-btn md-btn--sm" onclick="mdOpenTierDialog({{ json_encode($backend->getBackendId()) }})">＋ 新增档位</button>
        </div>
        <div class="md-hint" style="padding:2px 0 8px">同一模型名可按不同上下文长度分别限制并发；最低 Key 等级与后端基础配置独立生效。</div>
        @if(empty($tiers))
        <div class="md-hint" style="padding:6px 0 10px">尚未配置档位（留空则回退后端总容量）。</div>
        @else
        <div class="md-table-wrap" style="box-shadow:none;margin-bottom:0">
            <table class="md-table">
                <thead>
                <tr>
                    <th>模型名</th>
                    <th>上下文</th>
                    <th>档位并发</th>
                    <th>最低等级</th>
                    <th>启用</th>
                    <th style="text-align:right">操作</th>
                </tr>
                </thead>
                <tbody>
                @foreach($tiers as $t)
                <tr>
                    <td class="mono">{{ $t->getModelName() }}</td>
                    <td>
                        @if(isset($backendTierCtxLabels[$t->getId()]))
                        {{ $backendTierCtxLabels[$t->getId()] }} token
                        @else
                        {{ $t->getContextLength() }} token
                        @endif
                    </td>
                    <td>{{ $t->getTierConcurrency() != null ? $t->getTierConcurrency() : '不限' }}</td>
                    <td>Lv{{ $t->getMinLevel() }}</td>
                    <td>
                        @if($t->getEnabled())
                        <span class="md-chip md-chip--ok">启用</span>
                        @else
                        <span class="md-chip md-chip--neutral">停用</span>
                        @endif
                    </td>
                    <td>
                        <div class="md-cell-actions">
                            <button type="button" class="md-icon-btn md-icon-btn--sm" title="编辑档位" aria-label="编辑档位"
                                    onclick="mdOpenTierDialog({{ json_encode($backend->getBackendId()) }}, {{ $t->getId() }}, {{ json_encode($t->getModelName()) }}, {{ $t->getContextLength() }}, '{{ $t->getTierConcurrency() != null ? $t->getTierConcurrency() : '' }}', {{ $t->getMinLevel() }}, '{{ $t->getEnabled() ? '1' : '0' }}')">
                                <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M3 17.25V21h3.75L17.81 9.94l-3.75-3.75L3 17.25zM20.71 7.04c.39-.39.39-1.02 0-1.41l-2.34-2.34c-.39-.39-1.02-.39-1.41 0l-1.83 1.83 3.75 3.75 1.83-1.83z"/></svg>
                            </button>
                            <form method="post" action="/admin/backends/tiers/delete" id="delTierForm-{{ $t->getId() }}">
                                <input type="hidden" name="id" value="{{ $t->getId() }}">
                                <button type="button" class="md-icon-btn md-icon-btn--sm md-icon-btn--danger" title="删除档位" aria-label="删除档位"
                                        onclick="mdConfirm('删除该档位？确定继续？').then(function (ok) { if (ok) document.getElementById('delTierForm-{{ $t->getId() }}').submit(); })">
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
        @endif
    </div>
    <div class="provider-footer">
        <form method="post" action="/admin/backends/delete" id="delBackendForm-{{ $backend->getId() }}">
            <input type="hidden" name="id" value="{{ $backend->getId() }}">
            <button type="button" class="md-btn md-btn--sm md-btn--danger"
                    onclick="mdConfirm('删除后新请求不再调度到该后端。确定删除？','删除服务商').then(function (ok) { if (ok) document.getElementById('delBackendForm-{{ $backend->getId() }}').submit(); })">
                🗑 删除服务商
            </button>
        </form>
    </div>
</div>
@endforeach
</div>
@else
<div class="md-empty">
    <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M20 13H4c-.55 0-1 .45-1 1v6c0 .55.45 1 1 1h16c.55 0 1-.45 1-1v-6c0-.55-.45-1-1-1zm-2 5H6v-2h12v2zM18 11H6c-.55 0-1-.45-1-1V4c0-.55.45-1 1-1h12c.55 0 1 .45 1 1v6c0 .55-.45 1-1 1zm-2-5H8v2h8V6z"/></svg>
    <div class="md-empty-title">还没有 GPU 后端</div>
    <div class="md-empty-sub">添加第一台 vLLM 推理后端，网关即可开始调度请求。</div>
    <div style="margin-top:16px">
        <button type="button" class="md-btn md-btn--tonal" onclick="mdToggleDialog('createBackendDialog')">＋ 添加后端</button>
    </div>
</div>
@endif

{{-- 新建对话框：对齐 127「自定义接口」表单（服务商 ID / 名字 / 接口地址 / 协议 / API key / 模型区） --}}
<div class="md-dialog-overlay" id="createBackendDialog">
    <div class="md-dialog" role="dialog" aria-modal="true">
        <div class="md-dialog-title">添加后端</div>
        <form method="post" action="/admin/backends" id="createBackendForm">
            {{-- 后端默认容量 / 健康路径：不在表单展示，保持服务端默认行为 --}}
            <input type="hidden" name="capacity" value="1">
            <input type="hidden" name="healthPath" value="/health">
            <div class="md-dialog-body" style="margin-bottom:0">
                <div class="md-field--grid">
                    <div class="md-field">
                        <label>服务商 ID</label>
                        <mdui-text-field name="backendId" placeholder="留空自动生成 gpu-xxxxxxxx" variant="outlined"></mdui-text-field>
                        <div class="md-hint">留空自动生成 gpu-xxxxxxxx</div>
                    </div>
                    <div class="md-field">
                        <label>名字</label>
                        <mdui-text-field name="name" placeholder="如 3090 双卡机" required variant="outlined"></mdui-text-field>
                    </div>
                    <div class="md-field md-field--full">
                        <label>接口地址</label>
                        <mdui-text-field name="baseUrl" placeholder="http://10.0.0.8:8000" required variant="outlined"></mdui-text-field>
                        <div class="md-hint">OpenAI 兼容端点，例 http://10.0.0.8:8000</div>
                    </div>
                    <div class="md-field md-field--full">
                        <label>协议</label>
                        <mdui-select name="protocol" variant="outlined">
                            <mdui-menu-item value="">OpenAI Chat Completions</mdui-menu-item>
                            <mdui-menu-item value="OpenAI Responses">OpenAI Responses</mdui-menu-item>
                            <mdui-menu-item value="Anthropic Messages">Anthropic Messages</mdui-menu-item>
                            <mdui-menu-item value="Ollama">Ollama</mdui-menu-item>
                        </mdui-select>
                        <div class="md-hint">留空按 OpenAI Chat Completions</div>
                    </div>
                    <div class="md-field md-field--full">
                        <label>API key</label>
                        <mdui-text-field name="apiKey" type="password" placeholder="vLLM 的 Key" variant="outlined"></mdui-text-field>
                        <div class="md-hint">上游 vLLM API Key；留空透传客户端 Key</div>
                    </div>
                    <div class="md-field md-field--full">
                        <label>模型区</label>
                        <div class="md-hint" style="padding:8px 0">创建后在服务商卡片的「模型」区点「＋ 添加模型」逐条添加，或点「⟳ 获取模型列表」自动探测上游清单。模型清单不在这里填写。</div>
                    </div>
                </div>
            </div>
            <div class="md-dialog-actions">
                <mdui-button variant="text" onclick="mdToggleDialog('createBackendDialog')">取消</mdui-button>
                <mdui-button type="submit" variant="tonal">＋ 添加后端</mdui-button>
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
                        <mdui-text-field name="name" value="{{ $backend->getName() }}" variant="outlined"></mdui-text-field>
                    </div>
                    <div class="md-field">
                        <label>后端标识</label>
                        <input class="md-input" type="text" value="{{ $backend->getBackendId() }}" disabled>
                        <div class="md-hint">创建后不可修改</div>
                    </div>
                    <div class="md-field md-field--full">
                        <label>vLLM 地址（OpenAI 兼容端点）</label>
                        <mdui-text-field name="baseUrl" value="{{ $backend->getBaseUrl() }}" variant="outlined"></mdui-text-field>
                    </div>
                    <div class="md-field">
                        <label>容量（槽位权重）</label>
                        <mdui-text-field name="capacity" type="number" value="{{ $backend->getCapacity() }}" min="1" max="64" variant="outlined"></mdui-text-field>
                        <div class="md-hint">最大在途槽位；单并发后端（max_num_seqs=1）填 1</div>
                    </div>
                    <div class="md-field">
                        <label>健康路径</label>
                        <mdui-text-field name="healthPath" value="{{ $backend->resolvedHealthPath() }}" variant="outlined"></mdui-text-field>
                    </div>
                    <div class="md-field">
                        <label>上游 API Key</label>
                        @if($backend->hasApiKey())
                        <div class="md-hint" style="margin:0 0 4px">当前已设置：<span class="mono">{{ $backend->maskedApiKey() }}</span></div>
                        @endif
                        <div style="display:flex;align-items:center;gap:6px">
                            <input class="md-input" type="password" name="apiKey" id="backendApiKeyEdit-{{ $backend->getId() }}"
                                   placeholder="{{ $backend->hasApiKey() ? '留空保持不变，输入新值覆盖' : '未设置，可填入' }}" autocomplete="new-password" style="flex:1">
                            <button type="button" class="md-icon-btn md-icon-btn--sm" title="显示 / 隐藏" aria-label="显示或隐藏上游 API Key"
                                    onclick="mdToggleSecret('backendApiKeyEdit-{{ $backend->getId() }}', this)">
                                <svg class="md-eye-on" viewBox="0 0 24 24" aria-hidden="true"><path d="M12 4.5C7 4.5 2.73 7.61 1 12c1.73 4.39 6 7.5 11 7.5s9.27-3.11 11-7.5c-1.73-4.39-6-7.5-11-7.5zM12 17c-2.76 0-5-2.24-5-5s2.24-5 5-5 5 2.24 5 5-2.24 5-5 5zm0-8c-1.66 0-3 1.34-3 3s1.34 3 3 3 3-1.34 3-3-1.34-3-3-3z"/></svg>
                                <svg class="md-eye-off" viewBox="0 0 24 24" aria-hidden="true" style="display:none"><path d="M12 7c2.76 0 5 2.24 5 5 0 .65-.13 1.26-.36 1.83l2.92 2.92c1.51-1.26 2.7-2.89 3.43-4.75-1.73-4.39-6-7.5-11-7.5-1.4 0-2.74.25-3.98.7l2.16 2.16C10.74 7.13 11.35 7 12 7zM2 4.27l2.28 2.28.46.46C3.08 8.3 1.78 10.02 1 12c1.73 4.39 6 7.5 11 7.5 1.55 0 3.03-.3 4.38-.84l.42.42L19.73 22 21 20.73 3.27 3 2 4.27zM7.53 9.8l1.55 1.55c-.05.21-.08.43-.08.65 0 1.66 1.34 3 3 3 .22 0 .44-.03.65-.08l1.55 1.55c-.67.33-1.41.53-2.2.53-2.76 0-5-2.24-5-5 0-.79.2-1.53.53-2.2zm4.31-.78l3.15 3.15.02-.16c0-1.66-1.34-3-3-3l-.17.01z"/></svg>
                            </button>
                        </div>
                        <div class="md-hint">不修改请留空（留空提交=保持不变）；输入新值即覆盖；清空上游 Key 请点卡片上的「删除」按钮（转发将透传客户端 Key）</div>
                    </div>
                    <div class="md-field">
                        <label>主模型名</label>
                        <mdui-text-field name="defaultModel" value="{{ $backend->getDefaultModel() }}" variant="outlined"></mdui-text-field>
                        <div class="md-hint">可选</div>
                    </div>
                    <div class="md-field md-field--full">
                        <label>最低 Key 等级</label>
                        <mdui-text-field name="minLevel" type="number" value="{{ $backend->getMinLevel() }}" min="0" max="99" variant="outlined"></mdui-text-field>
                        <div class="md-hint">仅服务等级 ≥ 该值的 Key</div>
                    </div>
                    <div class="md-field">
                        <label>协议</label>
                        <mdui-select name="protocol" variant="outlined">
                            <mdui-menu-item value="" @if($backend->resolvedProtocol() == 'OpenAI Chat Completions')selected@endif>OpenAI Chat Completions</mdui-menu-item>
                            <mdui-menu-item value="OpenAI Responses" @if($backend->resolvedProtocol() == 'OpenAI Responses')selected@endif>OpenAI Responses</mdui-menu-item>
                            <mdui-menu-item value="Anthropic Messages" @if($backend->resolvedProtocol() == 'Anthropic Messages')selected@endif>Anthropic Messages</mdui-menu-item>
                            <mdui-menu-item value="Ollama" @if($backend->resolvedProtocol() == 'Ollama')selected@endif>Ollama</mdui-menu-item>
                        </mdui-select>
                    </div>
                    {{-- W178：模型清单不再在此手工编辑——卡片模型区「＋ 添加模型 / 编辑模型」逐条维护 --}}
                </div>
            </div>
            <div class="md-dialog-actions">
                <mdui-button variant="text" onclick="mdToggleDialog('editBackendDialog-{{ $backend->getId() }}')">取消</mdui-button>
                <mdui-button type="submit" variant="filled">保存</mdui-button>
            </div>
        </form>
    </div>
</div>
@endforeach

{{-- W178「编辑模型」共享弹窗：提交 /admin/backends/backend-model-entry（结构化字段逐条填写）。
     打开由 mdOpenEditModel(backendId, modelId, modelName, btn) 从按钮 data-* 回填。 --}}
<div class="md-dialog-overlay" id="modelEditDialog">
    <div class="md-dialog" role="dialog" aria-modal="true">
        <div class="md-dialog-title">编辑模型</div>
        <form method="post" action="/admin/backends/backend-model-entry" id="modelEditForm" onsubmit="return mdSubmitModelEntry(this)">
            <input type="hidden" name="id" id="modelEditBackendId" value="">
            <input type="hidden" name="model" id="modelEditModelName" value="">
            <div class="md-dialog-body" style="margin-bottom:0">
                <div class="md-field--grid">
                    <div class="md-field">
                        <label>模型 ID</label>
                        <input class="md-input mono" type="text" value="" disabled>
                        <div class="md-hint">已注册模型；改名请到模型管理页</div>
                    </div>
                    <div class="md-field">
                        <label>显示名称</label>
                        <input class="md-input" type="text" name="displayName" id="modelEditDisplayName" value="" placeholder="可空">
                    </div>
                    <div class="md-field">
                        <label>上下文窗口</label>
                        <input class="md-input" type="number" name="contextLength" id="modelEditContext" value="" min="0" step="1" placeholder="可空">
                    </div>
                    <div class="md-field">
                        <label>最大输出</label>
                        <input class="md-input" type="number" name="maxOutputTokens" id="modelEditMaxOut" value="" min="0" step="1" placeholder="可空">
                    </div>
                    <div class="md-field">
                        <label>最低 Key 等级</label>
                        <input class="md-input" type="number" name="minLevel" id="modelEditMinLevel" value="" min="0" step="1" placeholder="0=不限">
                        <div class="md-hint">仅服务等级 ≥ 该值的 Key</div>
                    </div>
                    <div class="md-field">
                        <label>档位并发</label>
                        <input class="md-input" type="number" name="tierConcurrency" id="modelEditTier" value="" min="0" step="1" placeholder="空=不限">
                        <div class="md-hint">该上下文档位的并发上限；上下文调小可调高，空=按后端容量</div>
                    </div>
                    <div class="md-field md-field--full">
                        <label>输入类型</label>
                        <div class="md-check-row md-card-input-types" id="modelEditInputTypes" onchange="mdSyncCardInputTypes(this)">
                            <label class="md-check-chip"><input type="checkbox" value="text" checked>文本</label>
                            <label class="md-check-chip"><input type="checkbox" value="image">图片</label>
                            <input type="hidden" name="inputTypes" id="modelEditInputTypesValue" value="text">
                        </div>
                    </div>
                    <div class="md-field md-field--full">
                        <div class="md-reasoning-block" data-reasoning-level="" oninput="mdStrengthChanged(this)" onchange="mdStrengthChanged(this)">
                            <div class="md-reasoning-top">
                                <label>推理</label>
                                <label class="md-switch" title="开启或关闭支持的思考强度">
                                    <input type="checkbox" class="md-reasoning-toggle" oninput="event.stopPropagation()" onchange="event.stopPropagation();mdToggleReasoning(this.closest('.md-reasoning-block'))">
                                    <span class="md-switch-track"></span>
                                </label>
                            </div>
                            <div class="md-reasoning-sub">支持的思考强度</div>
                            <div class="md-check-row md-strength-chips">
                                <label class="md-check-chip"><input type="checkbox" data-strength="off">关</label>
                                <label class="md-check-chip"><input type="checkbox" data-strength="minimal">极低</label>
                                <label class="md-check-chip"><input type="checkbox" data-strength="low">低</label>
                                <label class="md-check-chip"><input type="checkbox" data-strength="medium">中</label>
                                <label class="md-check-chip"><input type="checkbox" data-strength="high">高</label>
                                <label class="md-check-chip"><input type="checkbox" data-strength="xhigh">超高</label>
                                <label class="md-check-chip"><input type="checkbox" data-strength="max">最大</label>
                            </div>
                            <div class="md-strength-values">
                            <div class="md-strength-value-row" data-strength-value="off" style="display:none"><span>关</span><input class="md-input" type="text" value="" placeholder="省略(空)"></div>
                            <div class="md-strength-value-row" data-strength-value="minimal" style="display:none"><span>极低</span><input class="md-input" type="text" value="minimal"></div>
                            <div class="md-strength-value-row" data-strength-value="low" style="display:none"><span>低</span><input class="md-input" type="text" value="low"></div>
                            <div class="md-strength-value-row" data-strength-value="medium" style="display:none"><span>中</span><input class="md-input" type="text" value="medium"></div>
                            <div class="md-strength-value-row" data-strength-value="high" style="display:none"><span>高</span><input class="md-input" type="text" value="high"></div>
                            <div class="md-strength-value-row" data-strength-value="xhigh" style="display:none"><span>超高</span><input class="md-input" type="text" value="xhigh"></div>
                            <div class="md-strength-value-row" data-strength-value="max" style="display:none"><span>最大</span><input class="md-input" type="text" value="max"></div>
                            </div>
                            <input type="hidden" name="reasoningLevel" id="modelEditReasoning" value="">
                        </div>
                    </div>
                </div>
            </div>
            <div class="md-dialog-actions">
                <mdui-button variant="text" onclick="mdToggleDialog('modelEditDialog')">取消</mdui-button>
                <mdui-button type="submit" variant="filled">保存</mdui-button>
            </div>
        </form>
    </div>
</div>

{{-- W178 每后端「＋ 添加模型」弹窗：逐条结构化填写（模型 ID 必填），提交同一 backend-model-entry --}}
@foreach($backends as $backend)
<div class="md-dialog-overlay" id="addModelDialog-{{ $backend->getId() }}">
    <div class="md-dialog" role="dialog" aria-modal="true">
        <div class="md-dialog-title">添加模型</div>
        <form method="post" action="/admin/backends/backend-model-entry" id="addModelForm-{{ $backend->getId() }}" onsubmit="return mdSubmitModelEntry(this)">
            <input type="hidden" name="id" value="{{ $backend->getId() }}">
            <div class="md-dialog-body" style="margin-bottom:0">
                <div class="md-field--grid">
                    <div class="md-field md-field--full">
                        <label>模型 ID <span style="color:var(--md-error,#ba1a1a)">*</span></label>
                        <mdui-text-field name="model" required placeholder="如 qwen3.8-27b" variant="outlined"></mdui-text-field>
                        <div class="md-hint">与上游 vLLM 的模型名完全一致；自动并入该后端清单，未注册则按下方字段注册</div>
                    </div>
                    <div class="md-field">
                        <label>显示名称</label>
                        <mdui-text-field name="displayName" value="" placeholder="可空" variant="outlined"></mdui-text-field>
                    </div>
                    <div class="md-field">
                        <label>上下文窗口</label>
                        <mdui-text-field name="contextLength" type="number" value="" min="0" step="1" placeholder="可空" variant="outlined"></mdui-text-field>
                    </div>
                    <div class="md-field">
                        <label>最大输出</label>
                        <mdui-text-field name="maxOutputTokens" type="number" value="" min="0" step="1" placeholder="可空" variant="outlined"></mdui-text-field>
                    </div>
                    <div class="md-field">
                        <label>最低 Key 等级</label>
                        <mdui-text-field name="minLevel" type="number" value="" min="0" step="1" placeholder="0=不限" variant="outlined"></mdui-text-field>
                        <div class="md-hint">仅服务等级 ≥ 该值的 Key</div>
                    </div>
                    <div class="md-field">
                        <label>档位并发</label>
                        <mdui-text-field name="tierConcurrency" type="number" value="" min="0" step="1" placeholder="空=不限" variant="outlined"></mdui-text-field>
                        <div class="md-hint">该上下文档位的并发上限；上下文调小可调高，空=按后端容量</div>
                    </div>
                    <div class="md-field md-field--full">
                        <label>输入类型</label>
                        <div class="md-check-row md-card-input-types" onchange="mdSyncCardInputTypes(this)">
                            <label class="md-check-chip"><input type="checkbox" value="text" checked>文本</label>
                            <label class="md-check-chip"><input type="checkbox" value="image">图片</label>
                            <input type="hidden" name="inputTypes" value="text">
                        </div>
                    </div>
                    <div class="md-field md-field--full">
                        <div class="md-reasoning-block" data-reasoning-level="" oninput="mdStrengthChanged(this)" onchange="mdStrengthChanged(this)">
                            <div class="md-reasoning-top">
                                <label>推理</label>
                                <label class="md-switch" title="开启或关闭支持的思考强度">
                                    <input type="checkbox" class="md-reasoning-toggle" oninput="event.stopPropagation()" onchange="event.stopPropagation();mdToggleReasoning(this.closest('.md-reasoning-block'))">
                                    <span class="md-switch-track"></span>
                                </label>
                            </div>
                            <div class="md-reasoning-sub">支持的思考强度</div>
                            <div class="md-check-row md-strength-chips">
                                <label class="md-check-chip"><input type="checkbox" data-strength="off">关</label>
                                <label class="md-check-chip"><input type="checkbox" data-strength="minimal">极低</label>
                                <label class="md-check-chip"><input type="checkbox" data-strength="low">低</label>
                                <label class="md-check-chip"><input type="checkbox" data-strength="medium">中</label>
                                <label class="md-check-chip"><input type="checkbox" data-strength="high">高</label>
                                <label class="md-check-chip"><input type="checkbox" data-strength="xhigh">超高</label>
                                <label class="md-check-chip"><input type="checkbox" data-strength="max">最大</label>
                            </div>
                            <div class="md-strength-values">
                            <div class="md-strength-value-row" data-strength-value="off" style="display:none"><span>关</span><input class="md-input" type="text" value="" placeholder="省略(空)"></div>
                            <div class="md-strength-value-row" data-strength-value="minimal" style="display:none"><span>极低</span><input class="md-input" type="text" value="minimal"></div>
                            <div class="md-strength-value-row" data-strength-value="low" style="display:none"><span>低</span><input class="md-input" type="text" value="low"></div>
                            <div class="md-strength-value-row" data-strength-value="medium" style="display:none"><span>中</span><input class="md-input" type="text" value="medium"></div>
                            <div class="md-strength-value-row" data-strength-value="high" style="display:none"><span>高</span><input class="md-input" type="text" value="high"></div>
                            <div class="md-strength-value-row" data-strength-value="xhigh" style="display:none"><span>超高</span><input class="md-input" type="text" value="xhigh"></div>
                            <div class="md-strength-value-row" data-strength-value="max" style="display:none"><span>最大</span><input class="md-input" type="text" value="max"></div>
                            </div>
                            <input type="hidden" name="reasoningLevel" value="">
                        </div>
                    </div>
                </div>
            </div>
            <div class="md-dialog-actions">
                <mdui-button variant="text" onclick="mdToggleDialog('addModelDialog-{{ $backend->getId() }}')">取消</mdui-button>
                <mdui-button type="submit" variant="filled">保存</mdui-button>
            </div>
        </form>
    </div>
</div>
@endforeach

{{-- 「获取模型列表」弹窗（照参考图 02：搜索 + 全选 + 勾选清单 + 已在列表标注 + 已选 N 个 + 更新列表） --}}
<div class="md-dialog-overlay" id="fetchModelsDialog">
    <div class="md-dialog" role="dialog" aria-modal="true">
        <div class="md-dialog-title">获取模型列表</div>
        <div class="md-dialog-body" id="fetchModelsStatus" style="margin-bottom:8px">正在探测上游模型清单…</div>
        <div style="display:flex;align-items:center;gap:8px;margin-bottom:8px">
            <input class="md-input" type="text" id="fetchModelsSearch" placeholder="搜索模型" style="flex:1" oninput="mdFilterFetchModels()">
            <button type="button" class="md-btn md-btn--sm" onclick="mdToggleSelectAll()">全选</button>
        </div>
        <div id="fetchModelsList" style="max-height:320px;overflow:auto;display:flex;flex-direction:column;gap:2px"></div>
        <div class="md-dialog-actions" style="margin-top:12px;align-items:center">
            <span class="md-hint" id="fetchModelsCount" style="flex:1">已选 0 个</span>
            <button type="button" class="md-btn md-btn--text" onclick="mdToggleDialog('fetchModelsDialog')">取消</button>
            <button type="button" class="md-btn" id="fetchModelsUpdate" onclick="mdUpdateBackendModels()">更新列表</button>
        </div>
    </div>
</div>

{{-- W199：新增 / 编辑「模型档位与并发」共享弹窗 --}}
<div class="md-dialog-overlay" id="backendTierDialog">
    <div class="md-dialog" role="dialog" aria-modal="true">
        <div class="md-dialog-title" id="backendTierDialogTitle">新增模型档位</div>
        <form method="post" action="/admin/backends/tiers/save">
            <input type="hidden" name="backendId" id="btBackendId">
            <div class="md-dialog-body" style="margin-bottom:0">
                <div class="md-field--grid">
                    <div class="md-field">
                        <label for="btModelName">模型名</label>
                        <input class="md-input" type="text" id="btModelName" name="modelName" required>
                        <div class="md-hint">按 (后端, 模型名, 上下文) 唯一定位档位</div>
                    </div>
                    <div class="md-field">
                        <label for="btContextLength">上下文长度（token）</label>
                        <input class="md-input" type="number" id="btContextLength" name="contextLength" min="1" required>
                        <div class="md-hint">例如 262144 / 524288 / 1048576</div>
                    </div>
                    <div class="md-field">
                        <label for="btTierConcurrency">档位并发（路）</label>
                        <input class="md-input" type="number" id="btTierConcurrency" name="tierConcurrency" min="1" placeholder="留空=不限">
                        <div class="md-hint">留空回退后端总容量；与全局档位并发取最小</div>
                    </div>
                    <div class="md-field">
                        <label for="btMinLevel">最低 Key 等级</label>
                        <input class="md-input" type="number" id="btMinLevel" name="minLevel" value="0" min="0">
                        <div class="md-hint">key.level ≥ 该值才可用此档位</div>
                    </div>
                    <div class="md-field md-field--full">
                        <label for="btEnabled">启用</label>
                        <mdui-select id="btEnabled" name="enabled" variant="outlined">
                            <mdui-menu-item value="1">启用</mdui-menu-item>
                            <mdui-menu-item value="0">停用</mdui-menu-item>
                        </mdui-select>
                    </div>
                </div>
            </div>
            <div class="md-dialog-actions">
                <mdui-button variant="text" onclick="mdToggleDialog('backendTierDialog')">取消</mdui-button>
                <mdui-button type="submit" variant="filled">保存档位</mdui-button>
            </div>
        </form>
    </div>
</div>

<script>
(function () {
    // 「获取模型列表」弹窗状态：当前后端 id + 探测到的模型名 + 既有清单（标注「已在列表」）
    var state = { backendId: null, existing: [], fetched: [] };

    window.mdOpenFetchModels = function (backendId, btn) {
        state.backendId = backendId;
        // 既有清单从同区块隐藏 span 的 data-existing 读（模板已转义，DOM 自动还原）
        var span = btn ? btn.closest('.provider-section-title').querySelector('.md-existing-models') : null;
        var raw = span ? (span.getAttribute('data-existing') || '[]') : '[]';
        try { state.existing = JSON.parse(raw); } catch (e) { state.existing = []; }
        state.fetched = [];
        document.getElementById('fetchModelsStatus').textContent = '正在探测上游模型清单…';
        document.getElementById('fetchModelsSearch').value = '';
        document.getElementById('fetchModelsList').innerHTML = '';
        document.getElementById('fetchModelsCount').textContent = '已选 0 个';
        document.getElementById('fetchModelsUpdate').disabled = true;
        mdToggleDialog('fetchModelsDialog');
        fetch('/admin/backends/fetch-models', {
            method: 'POST',
            headers: { 'Accept': 'application/json', 'Content-Type': 'application/x-www-form-urlencoded' },
            body: 'id=' + encodeURIComponent(backendId)
        }).then(function (r) { return r.json(); }).then(function (j) {
            if (j && j.success) {
                state.fetched = j.models || [];
                document.getElementById('fetchModelsStatus').textContent =
                    '上游返回 ' + state.fetched.length + ' 个模型' + (j.contextLength ? '（上下文 ' + j.contextLength + '）' : '');
                mdRenderFetchModels();
                document.getElementById('fetchModelsUpdate').disabled = false;
            } else {
                document.getElementById('fetchModelsStatus').textContent =
                    '获取失败：' + ((j && j.message) || '未知错误');
            }
        }).catch(function (err) {
            document.getElementById('fetchModelsStatus').textContent = '获取失败：' + err;
        });
    };

    function mdRenderFetchModels() {
        var kw = (document.getElementById('fetchModelsSearch').value || '').trim().toLowerCase();
        var list = document.getElementById('fetchModelsList');
        list.innerHTML = '';
        state.fetched.forEach(function (name) {
            if (kw && name.toLowerCase().indexOf(kw) === -1) return;
            var inList = state.existing.some(function (m) { return m && m.toLowerCase() === name.toLowerCase(); });
            var row = document.createElement('label');
            row.style.cssText = 'display:flex;align-items:center;gap:8px;padding:8px 10px;border-radius:8px;cursor:pointer';
            var cb = document.createElement('input');
            cb.type = 'checkbox';
            cb.checked = inList;            // 与 DS Bot「模型服务商」一致：已在列表默认勾选，且可取消勾选以移除
            cb.disabled = false;
            cb.className = 'fetch-model-cb';
            cb.style.cssText = 'width:16px;height:16px;accent-color:var(--md-primary,#4f8cff);cursor:pointer;flex:none';
            cb.addEventListener('change', mdUpdateFetchCount);
            var nm = document.createElement('span');
            nm.textContent = name;
            nm.style.cssText = 'font-family:ui-monospace,Consolas,monospace;font-size:13px;flex:1';
            row.appendChild(cb);
            row.appendChild(nm);
            if (inList) {
                var tag = document.createElement('span');
                tag.className = 'md-chip md-chip--neutral';
                tag.textContent = '已在列表';
                row.appendChild(tag);
            }
            list.appendChild(row);
        });
        if (!list.children.length) {
            list.innerHTML = '<div class="md-hint" style="padding:10px">没有匹配的模型</div>';
        }
        mdUpdateFetchCount();
    }

    window.mdFilterFetchModels = mdRenderFetchModels;

    window.mdToggleSelectAll = function () {
        var cbs = document.querySelectorAll('#fetchModelsList .fetch-model-cb');
        var allOn = Array.prototype.every.call(cbs, function (c) { return c.checked; });
        Array.prototype.forEach.call(cbs, function (c) { c.checked = !allOn; });
        mdUpdateFetchCount();
    };

    function mdUpdateFetchCount() {
        var n = 0, plus = 0, minus = 0;
        document.querySelectorAll('#fetchModelsList .fetch-model-cb').forEach(function (c) {
            if (!c.checked) return;
            n++;
            var name = c.parentNode.querySelector('span').textContent;
            var inList = state.existing.some(function (m) { return m && m.toLowerCase() === name.toLowerCase(); });
            if (!inList) plus++;
        });
        state.existing.forEach(function (m) {
            var still = Array.prototype.some.call(document.querySelectorAll('#fetchModelsList .fetch-model-cb'), function (c) {
                return c.checked && c.parentNode.querySelector('span').textContent.toLowerCase() === String(m).toLowerCase();
            });
            if (!still) minus++;
        });
        var delta = (plus ? ' +' + plus : '') + (minus ? ' -' + minus : '');
        document.getElementById('fetchModelsCount').textContent = '已选 ' + n + ' 个' + delta;
    }

    window.mdUpdateBackendModels = function () {
        var picked = [];
        document.querySelectorAll('#fetchModelsList .fetch-model-cb').forEach(function (c) { if (c.checked) picked.push(c.parentNode.querySelector('span').textContent); });
        var norm = function (s) { return String(s || '').toLowerCase(); };
        var toAdd = picked.filter(function (name) {
            return !state.existing.some(function (m) { return norm(m) === norm(name); });
        });
        var toRemove = state.existing.filter(function (name) {
            return !picked.some(function (p) { return norm(p) === norm(name); });
        });
        if (!toAdd.length && !toRemove.length) { mdToast('模型清单未变更'); mdToggleDialog('fetchModelsDialog'); return; }
        var btn = document.getElementById('fetchModelsUpdate');
        btn.disabled = true;
        var chain = Promise.resolve();
        toRemove.forEach(function (name) {
            chain = chain.then(function () {
                return fetch('/admin/backends/remove-model', {
                    method: 'POST',
                    headers: { 'Accept': 'application/json', 'Content-Type': 'application/x-www-form-urlencoded' },
                    body: 'id=' + encodeURIComponent(state.backendId) + '&model=' + encodeURIComponent(name)
                }).then(function (r) { return r.json(); }).then(function (j) {
                    if (!j || !j.success) throw new Error((j && j.message) || '移除 ' + name + ' 失败');
                });
            });
        });
        if (toAdd.length) {
            chain = chain.then(function () {
                return fetch('/admin/backends/update-models', {
                    method: 'POST',
                    headers: { 'Accept': 'application/json', 'Content-Type': 'application/x-www-form-urlencoded' },
                    body: 'id=' + encodeURIComponent(state.backendId) + '&models=' + encodeURIComponent(toAdd.join(','))
                }).then(function (r) { return r.json(); }).then(function (j) {
                    if (!j || !j.success) throw new Error((j && j.message) || '更新失败');
                });
            });
        }
        chain.then(function () { mdToast('模型清单已更新'); location.reload(); })
            .catch(function (err) { btn.disabled = false; mdToast('更新失败：' + (err && err.message ? err.message : err)); });
    };

    // ============ W178「编辑模型」/「添加模型」结构化弹窗 ============
    // 输入类型复选 → hidden inputTypes（text,image）同步（.md-card-input-types 行的 onchange 引用此函数）
    window.mdSyncCardInputTypes = function (row) {
        if (!row) return;
        var picked = [];
        row.querySelectorAll('input[type="checkbox"]').forEach(function (c) { if (c.checked) picked.push(c.value); });
        var hidden = row.querySelector('input[type="hidden"]');
        if (hidden) hidden.value = picked.join(',');
    };

    // 回填共享「编辑模型」弹窗：从按钮 data-* 读已注册模型的结构化字段
    window.mdOpenEditModel = function (backendId, modelId, modelName, btn) {
        var d = btn ? btn.dataset : {};
        var set = function (id, v) { var el = document.getElementById(id); if (el) el.value = (v === null || v === undefined) ? '' : String(v); };
        set('modelEditBackendId', backendId);
        set('modelEditModelName', modelName);
        set('modelEditDisplayName', d.display);
        set('modelEditContext', d.context);
        set('modelEditMaxOut', d.maxout);
        set('modelEditMinLevel', d.mindle);
        set('modelEditTier', d.tier);
        var row = document.getElementById('modelEditInputTypes');
        var types = String(d.input || '').toLowerCase().split(/[,，\s]+/).filter(Boolean);
        if (row) {
            // W235：已存模型 inputTypes 为空（老数据/未填）时，编辑回显默认勾「文本」——
            // 所有模型都支持文本，与新建/默认口径一致；图片仍需用户主动勾选。
            if (!types.length) types = ['text'];
            row.querySelectorAll('input[type="checkbox"]').forEach(function (c) { c.checked = types.indexOf(c.value) >= 0; });
            var hidden = document.getElementById('modelEditInputTypesValue');
            if (hidden) hidden.value = types.join(',');
        }
        // 推理块回填（复用 layout 共享组件：data-reasoning-level 驱动复选 + hidden reasoningLevel）
        var block = document.querySelector('#modelEditDialog .md-reasoning-block');
        if (block) {
            block.setAttribute('data-reasoning-level', String(d.reason || ''));
            window.mdInitReasoningBlock(block);
        }
        mdToggleDialog('modelEditDialog');
    };

    // 弹窗提交：FormData POST /admin/backends/backend-model-entry，成功后关弹窗并刷新
    window.mdSubmitModelEntry = function (form) {
        fetch('/admin/backends/backend-model-entry', {
            method: 'POST',
            headers: { 'Accept': 'application/json' },
            body: new FormData(form)
        }).then(function (r) { return r.json(); }).then(function (j) {
            if (j && j.success) {
                mdToast(j.message || '已保存');
                var ov = form.closest('.md-dialog-overlay');
                if (ov) ov.classList.remove('open');
                location.reload();
            } else {
                mdToast('保存失败：' + ((j && j.message) || '未知错误'));
            }
        }).catch(function (err) { mdToast('保存失败：' + err); });
        return false;
    };

    // W180：新建对话框的「模型区」内联输入已移除（createBackend 本就不收 models 字段，纯死代码）。
    // 模型逐条添加统一走服务商卡片模型区的「＋ 添加模型」弹窗（mdSubmitModelEntry）。

    // 卡片「测试」：对主模型发最小补全验证连通
    // 测试连接结果消息：优先展示服务端归类错误码（W180b），便于区分 AUTH/UNKNOWN_MODEL/TIMEOUT 等
    window.mdTestMessage = function (j) {
        if (!j) return '测试失败';
        var msg = (j && j.message) ? j.message : '测试失败';
        var code = (j && j.errorCode) ? j.errorCode : '';
        return code ? (msg + '（' + code + '）') : msg;
    };

    window.mdTestBackend = function (backendId) {
        mdToast('测试中…');
        fetch('/admin/backends/test-model', {
            method: 'POST',
            headers: { 'Accept': 'application/json', 'Content-Type': 'application/x-www-form-urlencoded' },
            body: 'id=' + encodeURIComponent(backendId) + '&model='
        }).then(function (r) { return r.json(); }).then(function (j) {
            mdToast(mdTestMessage(j));
        }).catch(function (err) { mdToast('测试失败：' + err); });
    };

    // 卡片「冒烟测试」：向所选模型发真实短提示并校验返回内容非空（与 ⚡ 测试并列，互不替代）。
    // 模型名空时服务端回退主模型/清单第一个。超时 15~20 秒（上游真实推理可能慢）。
    window.mdSmokeTestBackend = function (backendId) {
        mdToast('冒烟测试中…');
        var ctrl = (typeof AbortController !== 'undefined') ? new AbortController() : null;
        var timer = ctrl ? setTimeout(function () { ctrl.abort(); }, 20000) : null;
        fetch('/admin/backends/smoke-test', {
            method: 'POST',
            headers: { 'Accept': 'application/json', 'Content-Type': 'application/x-www-form-urlencoded' },
            body: 'id=' + encodeURIComponent(backendId) + '&model=',
            signal: ctrl ? ctrl.signal : undefined
        }).then(function (r) { return r.json(); }).then(function (j) {
            if (timer) clearTimeout(timer);
            mdToast(j && j.message ? j.message : '冒烟测试失败');
        }).catch(function (err) {
            if (timer) clearTimeout(timer);
            mdToast('冒烟测试失败：' + (err && err.name === 'AbortError' ? '超时（20 秒）' : err));
        });
    };

    // 模型行「测试模型」
    window.mdTestModel = function (backendId, modelName, btn) {
        if (btn) { btn.disabled = true; btn.textContent = '⚡ 测试中…'; }
        fetch('/admin/backends/test-model', {
            method: 'POST',
            headers: { 'Accept': 'application/json', 'Content-Type': 'application/x-www-form-urlencoded' },
            body: 'id=' + encodeURIComponent(backendId) + '&model=' + encodeURIComponent(modelName)
        }).then(function (r) { return r.json(); }).then(function (j) {
            mdToast(mdTestMessage(j));
            if (btn) { btn.disabled = false; btn.textContent = '⚡ 测试模型'; }
        }).catch(function (err) {
            mdToast('测试失败：' + err);
            if (btn) { btn.disabled = false; btn.textContent = '⚡ 测试模型'; }
        });
    };

    // 模型行「移除」：从该服务商清单移除（已注册模型记录不受影响）
    window.mdRemoveModel = function (backendId, modelName) {
        fetch('/admin/backends/remove-model', {
            method: 'POST',
            headers: { 'Accept': 'application/json', 'Content-Type': 'application/x-www-form-urlencoded' },
            body: 'id=' + encodeURIComponent(backendId) + '&model=' + encodeURIComponent(modelName)
        }).then(function (r) { return r.json(); }).then(function (j) {
            if (j && j.success) { mdToast(j.message || '模型已移除'); location.reload(); }
            else { mdToast('移除失败：' + ((j && j.message) || '未知错误')); }
        }).catch(function (err) { mdToast('移除失败：' + err); });
    };

    // W199：新增 / 编辑后端「模型档位与并发」弹窗
    window.mdOpenTierDialog = function (backendId, tierId, modelName, contextLength, tierConcurrency, minLevel, enabled) {
        var editing = (tierId !== undefined && tierId !== null);
        document.getElementById('backendTierDialogTitle').textContent = editing ? '编辑模型档位' : '新增模型档位';
        document.getElementById('btBackendId').value = backendId;
        var m = document.getElementById('btModelName');
        var c = document.getElementById('btContextLength');
        m.value = modelName || '';
        c.value = contextLength || '';
        // 编辑时 (模型名, 上下文) 是唯一键，保持只读，避免 upsert 产生孤儿行
        m.readOnly = editing;
        c.readOnly = editing;
        document.getElementById('btTierConcurrency').value = tierConcurrency !== undefined && tierConcurrency !== null ? tierConcurrency : '';
        document.getElementById('btMinLevel').value = minLevel !== undefined && minLevel !== null ? minLevel : 0;
        document.getElementById('btEnabled').value = enabled === '0' ? '0' : '1';
        mdToggleDialog('backendTierDialog');
    };

})();
</script>

@endsection
