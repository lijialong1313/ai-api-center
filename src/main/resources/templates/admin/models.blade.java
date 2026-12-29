@extends('admin.layout')

@section('title', '模型管理')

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
            <h2 class="md-card-title">模型注册表</h2>
            <div class="md-hint" style="margin-top:4px">
                以模型名为唯一键登记，承载计费单价（每百万 token）与调度开关。
                未定价模型照常转发、token 记 0 费用；已定价模型按
                <span class="mono">prompt/1e6 × 输入单价 + completion/1e6 × 输出单价</span> 计费。
            </div>
        </div>
        <div style="display:flex;align-items:center;gap:10px">
            <span class="md-chip md-chip--neutral">共 {{ $modelTotal }} 个</span>
            @if($totalCost > 0)
            <span class="md-chip md-chip--primary">7 天费用 ¥{{ sprintf('%.2f', $totalCost) }}</span>
            @endif
            <form method="post" action="/admin/models/auto-create" id="autoCreateForm"
                  onsubmit="return mdAutoCreateConfirm()">
                <button type="submit" class="md-btn md-btn--tonal" id="autoCreateBtn">
                    <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M19 13h-6v6h-2v-6H5v-2h6V5h2v6h6v2z"/></svg>
                    自动创建全部探测模型
                </button>
            </form>
            <button type="button" class="md-btn md-btn--tonal" onclick="mdToggleDialog('createModelDialog')">＋ 添加模型</button>
        </div>
    </div>
</div>

<div class="md-table-wrap">
    <table class="md-table">
        <thead>
        <tr>
            <th>模型</th>
            <th>定价（每百万 token）</th>
            <th>上下文</th>
            <th>最大输出</th>
            <th>输入</th>
            <th>推理</th>
            <th>最低等级</th>
            <th>7 天用量</th>
            <th>7 天费用</th>
            <th>状态</th>
            <th style="text-align:right">操作</th>
        </tr>
        </thead>
        <tbody>
        @if(empty($models))
        <tr><td colspan="11" style="text-align:center;padding:40px 0;color:var(--md-on-surface-variant)">
            暂无模型。点击「添加模型」注册第一个模型。
        </td></tr>
        @else
        @foreach($models as $m)
        @php
            $u = $usage[$m->getModelName()] ?? null;
        @endphp
        <tr>
            <td>
                {{ $m->resolvedDisplayName() }}<br>
                <span class="mono muted" style="font-size:11px">{{ $m->getModelName() }}</span>
            </td>
            <td>
                @if($m->isPriced())
                <span class="mono">输入 {{ sprintf('%.2f', $m->getPromptPricePerM()) }} {{ $m->resolvedCurrency() }}<br>输出 {{ sprintf('%.2f', $m->getCompletionPricePerM()) }} {{ $m->resolvedCurrency() }}</span>
                @else
                <span class="md-chip md-chip--warn">未定价</span>
                @endif
            </td>
            <td>
                @if($m->getContextLength() != null)
                <span class="mono">{{ $m->getContextLength() }}</span>
                @else
                <span class="muted">—</span>
                @endif
            </td>
            <td>
                @if($m->getMaxOutputTokens() != null)
                <span class="mono">{{ $m->getMaxOutputTokens() }}</span>
                @else
                <span class="muted">—</span>
                @endif
            </td>
            <td>
                @if($m->getInputTypes() != null && strlen(trim($m->getInputTypes())) > 0)
                <span class="md-chip md-chip--neutral">{{ $m->getInputTypes() }}</span>
                @else
                <span class="md-chip md-chip--neutral">text</span>
                @endif
            </td>
            <td>
                @if($m->getReasoningLevel() != null && strlen(trim($m->getReasoningLevel())) > 0 && $m->getReasoningLevel() != 'off')
                <span class="md-chip md-chip--warn">{{ $m->getReasoningLevel() }}</span>
                @else
                <span class="muted">关</span>
                @endif
            </td>
            <td>
                @if($m->getMinLevel() != null && $m->getMinLevel() > 0)
                <span class="md-chip md-chip--neutral">Lv{{ $m->getMinLevel() }}</span>
                @else
                <span class="muted">不限</span>
                @endif
            </td>
            <td>
                @if($u != null)
                <span class="mono">{{ sprintf('%.2f', $u->totalTokensM()) }} M token</span><br>
                <span class="muted" style="font-size:11px">{{ $u->requests }} 次请求</span>
                @else
                <span class="muted">—</span>
                @endif
            </td>
            <td>
                @if($u != null && $u->priced)
                <span class="mono">{{ sprintf('%.2f', $u->cost) }} {{ $m->resolvedCurrency() }}</span>
                @elseif($u != null)
                <span class="muted">未定价</span>
                @else
                <span class="muted">—</span>
                @endif
            </td>
            <td>
                <form method="post" action="/admin/models/toggle">
                    <input type="hidden" name="id" value="{{ $m->getId() }}">
                    <label class="md-switch" title="{{ $m->isEnabled() ? '点击禁用' : '点击启用' }}">
                        <input type="checkbox" @if($m->isEnabled())checked@endif onchange="this.form.submit()">
                        <span class="md-switch-track"></span>
                    </label>
                </form>
            </td>
            <td class="md-cell-actions">
                <button type="button" class="md-btn md-btn--sm md-btn--tonal"
                        onclick="mdOpenEditModel({{ $m->getId() }}, {{ json_encode($m->getModelName()) }}, {{ json_encode($m->getDisplayName() ?: '') }}, {{ $m->getPromptPricePerM() !== null ? $m->getPromptPricePerM() : 'null' }}, {{ $m->getCompletionPricePerM() !== null ? $m->getCompletionPricePerM() : 'null' }}, {{ json_encode($m->resolvedCurrency()) }}, {{ $m->getContextLength() !== null ? $m->getContextLength() : 'null' }}, {{ $m->getMaxOutputTokens() !== null ? $m->getMaxOutputTokens() : 'null' }}, {{ json_encode($m->getInputTypes() ?: '') }}, {{ json_encode($m->getReasoningLevel() ?: '') }}, {{ $m->isEnabled() ? 'true' : 'false' }}, {{ $m->getMinLevel() !== null ? $m->getMinLevel() : 'null' }}, {{ $m->getTierConcurrency() !== null ? $m->getTierConcurrency() : 'null' }})">
                    编辑
                </button>
                <button type="button" class="md-btn md-btn--sm md-btn--danger"
                        onclick="mdConfirm('确定删除模型 {{ $m->getModelName() }}？此操作不可恢复。','删除模型').then(function(ok){ if(ok) document.getElementById('deleteModelForm_{{ $m->getId() }}').submit(); })">
                    删除
                </button>
                <form id="deleteModelForm_{{ $m->getId() }}" method="post" action="/admin/models/delete" style="display:none;">
                    <input type="hidden" name="id" value="{{ $m->getId() }}">
                </form>
            </td>
        </tr>
        @endforeach
        @endif
        </tbody>
    </table>
</div>

{{-- 新建模型对话框 --}}
<div id="createModelDialog" class="md-dialog-overlay">
    <div class="md-dialog">
        <h3 class="md-dialog-title">添加模型</h3>
        <form method="post" action="/admin/models">
            <div class="md-field md-field--grid">
                <div class="md-field">
                    <label class="md-label">模型名 *</label>
                    <input type="text" name="modelName" class="md-input" required placeholder="如 deepseek-v3">
                </div>
                <div class="md-field">
                    <label class="md-label">展示名</label>
                    <input type="text" name="displayName" class="md-input" placeholder="可空，缺省回退模型名">
                </div>
                <div class="md-field">
                    <label class="md-label">输入单价（每百万 token）</label>
                    <input type="number" name="promptPricePerM" class="md-input" step="0.01" min="0" placeholder="可空=未定价">
                </div>
                <div class="md-field">
                    <label class="md-label">输出单价（每百万 token）</label>
                    <input type="number" name="completionPricePerM" class="md-input" step="0.01" min="0" placeholder="可空=未定价">
                </div>
                <div class="md-field">
                    <label class="md-label">币种</label>
                    <select name="currency" class="md-select">
                        <option value="CNY">CNY（人民币）</option>
                        <option value="USD">USD（美元）</option>
                    </select>
                </div>
                <div class="md-field">
                    <label class="md-label">上下文长度</label>
                    <input type="number" name="contextLength" class="md-input" step="1" min="0" placeholder="可空">
                </div>
                <div class="md-field">
                    <label class="md-label">最大输出</label>
                    <input type="number" name="maxOutputTokens" class="md-input" step="1" min="0" placeholder="可空">
                </div>
                <div class="md-field">
                    <label class="md-label">最低等级</label>
                    <input type="number" name="minLevel" class="md-input" step="1" min="0" placeholder="0=不限，越大要求越高">
                </div>
                <div class="md-field">
                    <label class="md-label">档位并发</label>
                    <input type="number" name="tierConcurrency" class="md-input" step="1" min="0" placeholder="空=不限，按后端容量">
                </div>
                <div class="md-field">
                    <label class="md-label">输入类型</label>
                    <div class="md-check-row" onchange="mdCreateSyncInputTypes(this)">
                        <label class="md-check-chip"><input type="checkbox" value="text" checked>文本</label>
                        <label class="md-check-chip"><input type="checkbox" value="image">图片</label>
                        <input type="hidden" name="inputTypes" value="text">
                    </div>
                </div>
                <div class="md-field md-field--full">
                            <div class="md-reasoning-block md-dialog-reasoning" data-reasoning-level="" oninput="mdStrengthChanged(this)" onchange="mdStrengthChanged(this)">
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
                            <div class="md-strength-value-row" data-strength-value="off" style="display:none"><span>关</span><input class="md-input" type="text" value=""  placeholder="省略(空)"></div>
                            <div class="md-strength-value-row" data-strength-value="minimal" style="display:none"><span>极低</span><input class="md-input" type="text" value="minimal" ></div>
                            <div class="md-strength-value-row" data-strength-value="low" style="display:none"><span>低</span><input class="md-input" type="text" value="low" ></div>
                            <div class="md-strength-value-row" data-strength-value="medium" style="display:none"><span>中</span><input class="md-input" type="text" value="medium" ></div>
                            <div class="md-strength-value-row" data-strength-value="high" style="display:none"><span>高</span><input class="md-input" type="text" value="high" ></div>
                            <div class="md-strength-value-row" data-strength-value="xhigh" style="display:none"><span>超高</span><input class="md-input" type="text" value="xhigh" ></div>
                            <div class="md-strength-value-row" data-strength-value="max" style="display:none"><span>最大</span><input class="md-input" type="text" value="max" ></div>
                            </div>
                            <input type="hidden" name="reasoningLevel" value="">
                        </div>
                </div>
                <div class="md-field md-field--full">
                    <label class="md-switch">
                        <input type="checkbox" name="enabled" value="1" checked>
                        <span class="md-switch-track"></span>
                        <span style="margin-left:8px">启用（参与调度与计费）</span>
                    </label>
                </div>
            </div>
            <div class="md-dialog-actions">
                <button type="button" class="md-btn md-btn--text" onclick="mdToggleDialog('createModelDialog')">取消</button>
                <button type="submit" class="md-btn md-btn--tonal">＋ 添加模型</button>
            </div>
        </form>
    </div>
</div>

{{-- 编辑模型对话框：卡片式两栏（对齐用户提供的模型卡片样式，沿用 layout 的 MD3 令牌） --}}
<style>
#editModelDialog .md-dialog { width: min(900px, 100%); padding: 18px; background: var(--md-surface-container-low); }
#editModelDialog .model-edit-card {
    background: var(--md-surface); border-radius: var(--md-radius-lg);
    box-shadow: var(--md-shadow-1); padding: 18px 22px 16px;
}
#editModelDialog .mec-head { display:flex; align-items:center; justify-content:space-between; gap:12px; flex-wrap:wrap; margin-bottom:16px; }
#editModelDialog .mec-title { font-size:16px; font-weight:600; letter-spacing:.2px; }
#editModelDialog .mec-chips { display:flex; align-items:center; gap:6px; flex-wrap:wrap; }
#editModelDialog .mec-badge {
    display:inline-flex; align-items:center; justify-content:center; min-width:32px; height:24px;
    padding:0 8px; border-radius:6px; background:var(--md-surface-container-high);
    color:var(--md-on-surface-variant); font-size:11.5px; font-weight:600; white-space:nowrap;
}
#editModelDialog .mec-badge--on { background:var(--md-primary-container); color:var(--md-on-primary-container); }
#editModelDialog .mec-badge--off { opacity:.55; }
#editModelDialog .mec-grid { display:grid; grid-template-columns:1fr 1fr; gap:0 20px; }
#editModelDialog .mec-grid .md-field { margin-bottom:14px; }
#editModelDialog .mec-row { display:flex; align-items:center; gap:14px; flex-wrap:wrap; margin-bottom:12px; }
#editModelDialog .mec-row-label { width:62px; flex-shrink:0; font-size:12px; font-weight:500; color:var(--md-on-surface-variant); }
#editModelDialog .mec-select-group { display:flex; align-items:center; gap:10px; flex-wrap:wrap; flex:1; }
#editModelDialog .mec-chip-btn {
    display:inline-flex; align-items:center; gap:6px; height:32px; padding:0 15px;
    border-radius:var(--md-radius-full); border:1px solid var(--md-outline-variant);
    background:var(--md-surface); color:var(--md-on-surface-variant);
    font:inherit; font-size:13px; font-weight:500; cursor:pointer; transition:all .15s;
}
#editModelDialog .mec-chip-btn:hover:not([disabled]) { border-color:var(--md-primary); color:var(--md-primary); }
#editModelDialog .mec-chip-btn.active {
    background:var(--md-primary-container); border-color:var(--md-primary);
    color:var(--md-on-primary-container); font-weight:600;
}
#editModelDialog .mec-chip-btn[disabled] { opacity:.45; cursor:not-allowed; }
#editModelDialog .mec-chip-icon { font-size:14px; line-height:1; }
#editModelDialog .mec-map {
    display:flex; align-items:center; gap:8px 12px; flex-wrap:wrap; flex:1;
    font-size:12px; color:var(--md-on-surface-variant);
}
#editModelDialog .mec-map-item { display:inline-flex; align-items:center; gap:6px; }
#editModelDialog .mec-map-item .mec-map-val {
    display:inline-flex; align-items:center; min-width:64px; height:30px; padding:0 10px;
    border:1px solid var(--md-outline-variant); border-radius:var(--md-radius-sm);
    background:var(--md-surface); font-family:ui-monospace,SFMono-Regular,Consolas,"Courier New",monospace;
    font-size:12px; color:var(--md-on-surface);
}
#editModelDialog .mec-map-item.active .mec-map-val {
    border-color:var(--md-primary); background:var(--md-primary-container);
    color:var(--md-on-primary-container); font-weight:600;
}
#editModelDialog .mec-secondary {
    margin-top:14px; padding-top:12px; border-top:1px dashed var(--md-outline-variant);
}
#editModelDialog .mec-secondary summary {
    cursor:pointer; font-size:12.5px; font-weight:600; color:var(--md-on-surface-variant);
    list-style:none; display:flex; align-items:center; gap:6px;
}
#editModelDialog .mec-secondary summary::-webkit-details-marker { display:none; }
#editModelDialog .mec-secondary summary::before { content:'▸'; font-size:11px; }
#editModelDialog .mec-secondary[open] summary { margin-bottom:12px; }
#editModelDialog .mec-secondary[open] summary::before { content:'▾'; }
#editModelDialog .mec-foot { display:flex; align-items:center; justify-content:space-between; gap:12px; margin-top:16px; }
@media (max-width: 720px) {
    #editModelDialog .md-dialog { padding:10px; }
    #editModelDialog .model-edit-card { padding:14px 14px 12px; }
    #editModelDialog .mec-grid { grid-template-columns:1fr; gap:0; }
    #editModelDialog .mec-row-label { width:100%; }
}
</style>

<div id="editModelDialog" class="md-dialog-overlay">
    <div class="md-dialog">
        <div class="model-edit-card">
            <div class="mec-head">
                <div class="mec-title" id="editModelTitle">编辑模型</div>
                <div class="mec-chips">
                    <span class="mec-badge" id="editChipContext">—</span>
                    <span class="mec-badge" id="editChipInput">文字</span>
                    <span class="mec-badge" id="editChipReasoning">关</span>
                    <span class="mec-badge" id="editChipEnabled">启用</span>
                </div>
            </div>
            <form method="post" action="/admin/models/update" id="editModelForm" onsubmit="return mdEditSubmit()">
                <input type="hidden" name="id" id="editModelId">
                <input type="hidden" name="inputTypes" id="editInputTypes">
                <input type="hidden" name="contextLength" id="editContextLength">
                <input type="hidden" name="maxOutputTokens" id="editMaxOutput">
                <input type="hidden" name="minLevel" id="editMinLevel" value="">
                <input type="hidden" name="tierConcurrency" id="editTierConcurrency" value="">
                <div class="mec-grid">
                    <div class="md-field">
                        <label class="md-label" for="editDisplayName">显示名称</label>
                        <input type="text" name="displayName" class="md-input" id="editDisplayName" placeholder="可空，缺省回退模型名">
                    </div>
                    <div class="md-field">
                        <label class="md-label" for="editModelName">模型 ID</label>
                        <input type="text" class="md-input mono" id="editModelName" disabled>
                    </div>
                    <div class="md-field">
                        <label class="md-label" for="editContextPreset">上下文窗口</label>
                        <select class="md-select" id="editContextPreset" onchange="mdEditContextChange()">
                            <option value="">未设置</option>
                            <option value="1000000">1M</option>
                            <option value="128000">128K</option>
                            <option value="200000">200K</option>
                            <option value="256000">256K</option>
                            <option value="512000">512K</option>
                            <option value="custom">自定义…</option>
                        </select>
                        <input type="number" class="md-input" id="editContextCustom" min="0" step="1"
                               placeholder="上下文 token 数" style="display:none;margin-top:6px">
                    </div>
                    <div class="md-field">
                        <label class="md-label" for="editMaxOutputText">最大输出</label>
                        <input type="text" class="md-input" id="editMaxOutputText"
                               placeholder="如 128K 或 128000" title="支持 128K / 1M 或直接数字（K=1000，M=1000000）">
                    </div>
                    <div class="md-field">
                        <label class="md-label" for="editMinLevelText">最低等级</label>
                        <input type="number" class="md-input" id="editMinLevelText" min="0" step="1"
                               placeholder="0=不限，越大要求越高" oninput="mdEditMinLevelChanged(this)">
                    </div>
                    <div class="md-field">
                        <label class="md-label" for="editTierConcurrencyText">档位并发</label>
                        <input type="number" class="md-input" id="editTierConcurrencyText" min="0" step="1"
                               placeholder="空=不限，按后端容量" oninput="mdEditTierConcurrencyChanged(this)">
                    </div>
                </div>

                <div class="mec-row">
                    <span class="mec-row-label">输入</span>
                    <div class="mec-select-group">
                        <label class="md-check-chip"><input type="checkbox" data-input="text" onchange="mdEditToggleInput('text')">文本</label>
                        <label class="md-check-chip"><input type="checkbox" data-input="image" onchange="mdEditToggleInput('image')">图片</label>
                    </div>
                </div>

                <div class="mec-row" style="margin-bottom:12px">
                    <span class="mec-row-label">推理</span>
                    <div class="mec-select-group" style="flex:1">
                        <div class="md-reasoning-block md-edit-reasoning" id="editReasoningBlock" data-reasoning-level="" oninput="mdStrengthChanged(this)" onchange="mdStrengthChanged(this)">
                            <div class="md-reasoning-top">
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
                            <div class="md-strength-value-row" data-strength-value="off" style="display:none"><span>关</span><input class="md-input" type="text" value=""  placeholder="省略(空)"></div>
                            <div class="md-strength-value-row" data-strength-value="minimal" style="display:none"><span>极低</span><input class="md-input" type="text" value="minimal" ></div>
                            <div class="md-strength-value-row" data-strength-value="low" style="display:none"><span>低</span><input class="md-input" type="text" value="low" ></div>
                            <div class="md-strength-value-row" data-strength-value="medium" style="display:none"><span>中</span><input class="md-input" type="text" value="medium" ></div>
                            <div class="md-strength-value-row" data-strength-value="high" style="display:none"><span>高</span><input class="md-input" type="text" value="high" ></div>
                            <div class="md-strength-value-row" data-strength-value="xhigh" style="display:none"><span>超高</span><input class="md-input" type="text" value="xhigh" ></div>
                            <div class="md-strength-value-row" data-strength-value="max" style="display:none"><span>最大</span><input class="md-input" type="text" value="max" ></div>
                            </div>
                            <input type="hidden" name="reasoningLevel" id="editReasoningLevel" value="">
                        </div>
                    </div>
                </div>

                <details class="mec-secondary">
                    <summary>定价与启用（次要设置）</summary>
                    <div class="mec-grid" style="margin-top:12px">
                        <div class="md-field">
                            <label class="md-label">输入单价（每百万 token）</label>
                            <input type="number" name="promptPricePerM" class="md-input" step="0.01" min="0" id="editPromptPrice" placeholder="可空=未定价">
                        </div>
                        <div class="md-field">
                            <label class="md-label">输出单价（每百万 token）</label>
                            <input type="number" name="completionPricePerM" class="md-input" step="0.01" min="0" id="editCompletionPrice" placeholder="可空=未定价">
                        </div>
                        <div class="md-field">
                            <label class="md-label">币种</label>
                            <select name="currency" class="md-select" id="editCurrency">
                                <option value="CNY">CNY（人民币）</option>
                                <option value="USD">USD（美元）</option>
                            </select>
                        </div>
                        <div class="md-field" style="justify-content:flex-end">
                            <label class="md-switch">
                                <input type="checkbox" name="enabled" value="1" id="editEnabled">
                                <span class="md-switch-track"></span>
                                <span style="margin-left:8px">启用（参与调度与计费）</span>
                            </label>
                        </div>
                    </div>
                </details>

                <div class="mec-foot">
                    <button type="button" class="md-btn md-btn--outlined md-btn--sm"
                            title="模型注册表未与具体 GPU 后端绑定，连通性测试请在「GPU 后端」页对相应后端执行"
                            onclick="mdToast('模型未绑定具体后端：请到「GPU 后端」页按后端执行「⚡ 测试模型」')">⚡ 测试模型</button>
                    <div style="display:flex;gap:8px">
                        <button type="button" class="md-btn md-btn--text" onclick="mdToggleDialog('editModelDialog')">取消</button>
                        <button type="submit" class="md-btn">保存</button>
                    </div>
                </div>
            </form>
        </div>
    </div>
</div>

<script>
(function () {
    window.mdCreateSyncInputTypes = function (row) {
        var picked = [];
        row.querySelectorAll('input[type="checkbox"]').forEach(function (c) { if (c.checked) picked.push(c.value); });
        if (!picked.length) { row.querySelector('input[type="checkbox"]').checked = true; picked = ['text']; }
        row.querySelector('input[name="inputTypes"]').value = picked.join(',');
    };

    window.mdEditReasonings = [
        { label: '关',   value: 'off',     api: '省略' },
        { label: '极低', value: 'minimal', api: 'minimal' },
        { label: '低',   value: 'low',     api: 'low' },
        { label: '中',   value: 'medium',  api: 'medium' },
        { label: '高',   value: 'high',    api: 'high' },
        { label: '超高', value: 'xhigh',   api: 'xhigh' },
        { label: '最大', value: 'max',     api: 'max' }
    ];
    window.mdEditState = { input: ['text'], reasoning: 'off' };

    window.mdEditFormatTokens = function (n) {
        if (n === null || n === undefined || n === '' || isNaN(Number(n))) return '';
        var v = Number(n);
        if (v <= 0) return String(v);
        if (v % 1000000 === 0) return (v / 1000000) + 'M';
        if (v % 1000 === 0 && v >= 1000) return (v / 1000) + 'K';
        return String(v);
    };

    window.mdEditParseTokens = function (raw) {
        var s = String(raw === null || raw === undefined ? '' : raw).trim().toUpperCase().replace(/[\s_]/g, '');
        if (!s) return { ok: true, value: '' };
        var m = /^(\d+(?:\.\d+)?)([KM]?)$/.exec(s);
        if (!m) return { ok: false, value: '' };
        var num = Number(m[1]);
        if (m[2] === 'K') num = num * 1000;
        else if (m[2] === 'M') num = num * 1000000;
        var v = Math.round(num);
        if (!isFinite(v) || v <= 0) return { ok: false, value: '' };
        return { ok: true, value: String(v) };
    };

    window.mdEditSyncHeader = function () {
        var preset = document.getElementById('editContextPreset');
        var custom = document.getElementById('editContextCustom');
        var ctxVal = preset.value === 'custom' ? custom.value : preset.value;
        document.getElementById('editChipContext').textContent = ctxVal ? (mdEditFormatTokens(ctxVal) || '—') : '—';
        var inp = window.mdEditState.input;
        document.getElementById('editChipInput').textContent = inp.length > 1 ? '文字+图片' : (inp[0] === 'image' ? '图片' : '文字');
        var rVal = String(document.getElementById('editReasoningLevel').value || '').trim().toLowerCase();
        var rTokens = rVal ? rVal.split(/[,，\s]+/).filter(Boolean) : [];
        var labels = [];
        for (var i = 0; i < mdEditReasonings.length; i++) {
            if (rTokens.indexOf(mdEditReasonings[i].value) >= 0) labels.push(mdEditReasonings[i].label);
        }
        if (!labels.length && rTokens.length) labels = rTokens;
        var rEl = document.getElementById('editChipReasoning');
        rEl.textContent = labels.length ? ('推理 · ' + labels.join('/')) : '关';
        rEl.className = 'mec-badge' + (labels.length ? ' mec-badge--on' : ' mec-badge--off');
        var eEl = document.getElementById('editChipEnabled');
        var on = document.getElementById('editEnabled').checked;
        eEl.textContent = on ? '启用' : '停用';
        eEl.className = 'mec-badge' + (on ? ' mec-badge--on' : ' mec-badge--off');
    };

    window.mdEditContextChange = function () {
        var preset = document.getElementById('editContextPreset');
        var custom = document.getElementById('editContextCustom');
        custom.style.display = preset.value === 'custom' ? '' : 'none';
        if (preset.value === 'custom') custom.focus();
        var val = preset.value === 'custom' ? custom.value : preset.value;
        document.getElementById('editContextLength').value = val;
        mdEditSyncHeader();
    };

    window.mdEditToggleInput = function (kind) {
        var arr = window.mdEditState.input;
        var idx = arr.indexOf(kind);
        if (idx >= 0) arr.splice(idx, 1); else arr.push(kind);
        arr.sort();
        document.getElementById('editInputTypes').value = arr.join(',');
        mdEditRenderInput();
        mdEditSyncHeader();
    };

    window.mdEditRenderInput = function () {
        var cbs = document.querySelectorAll('#editModelDialog [data-input]');
        for (var i = 0; i < cbs.length; i++) {
            cbs[i].checked = window.mdEditState.input.indexOf(cbs[i].getAttribute('data-input')) >= 0;
        }
    };

    window.mdEditMinLevelChanged = function (el) {
        document.getElementById('editMinLevel').value = el.value.trim();
    };

    window.mdEditTierConcurrencyChanged = function (el) {
        document.getElementById('editTierConcurrency').value = el.value.trim();
    };

    window.mdEditSubmit = function () {
        var ctx = document.getElementById('editContextPreset').value === 'custom'
            ? document.getElementById('editContextCustom').value
            : document.getElementById('editContextPreset').value;
        if (ctx !== '' && (isNaN(Number(ctx)) || Number(ctx) < 0)) {
            mdToast('上下文窗口必须是非负整数');
            return false;
        }
        var out = mdEditParseTokens(document.getElementById('editMaxOutputText').value);
        if (!out.ok) {
            mdToast('最大输出格式有误：请用 128K / 1M 或正整数');
            return false;
        }
        var minLv = document.getElementById('editMinLevelText').value.trim();
        if (minLv !== '' && (isNaN(Number(minLv)) || Number(minLv) < 0)) {
            mdToast('最低等级必须是非负整数');
            return false;
        }
        var tierCon = document.getElementById('editTierConcurrencyText').value.trim();
        if (tierCon !== '' && (isNaN(Number(tierCon)) || Number(tierCon) < 0)) {
            mdToast('档位并发必须是非负整数');
            return false;
        }
        document.getElementById('editMinLevel').value = minLv;
        document.getElementById('editTierConcurrency').value = tierCon;
        document.getElementById('editContextLength').value = ctx;
        document.getElementById('editMaxOutput').value = out.value;
        return true;
    };

    window.mdOpenEditModel = function (id, name, displayName, promptPrice, completionPrice, currency, contextLength, maxOutput, inputTypes, reasoningLevel, enabled, minLevel, tierConcurrency) {
        document.getElementById('editModelId').value = id;
        document.getElementById('editModelName').value = name;
        document.getElementById('editModelTitle').textContent = displayName || name;
        document.getElementById('editDisplayName').value = displayName || '';
        document.getElementById('editPromptPrice').value = promptPrice !== null ? promptPrice : '';
        document.getElementById('editCompletionPrice').value = completionPrice !== null ? completionPrice : '';
        document.getElementById('editCurrency').value = currency || 'CNY';
        document.getElementById('editEnabled').checked = enabled;
        document.getElementById('editEnabled').onchange = mdEditSyncHeader;

        var preset = document.getElementById('editContextPreset');
        var custom = document.getElementById('editContextCustom');
        var ctxStr = contextLength !== null && contextLength !== undefined ? String(contextLength) : '';
        var matched = false;
        for (var i = 0; i < preset.options.length; i++) {
            if (preset.options[i].value === ctxStr) { matched = true; break; }
        }
        if (ctxStr && !matched) { preset.value = 'custom'; custom.value = ctxStr; }
        else { preset.value = ctxStr; custom.value = ''; }
        document.getElementById('editContextCustom').style.display = preset.value === 'custom' ? '' : 'none';
        document.getElementById('editContextLength').value = ctxStr;
        document.getElementById('editMaxOutputText').value = maxOutput !== null && maxOutput !== undefined ? mdEditFormatTokens(maxOutput) : '';
        var minLv = minLevel !== null && minLevel !== undefined ? String(minLevel) : '';
        document.getElementById('editMinLevelText').value = minLv;
        document.getElementById('editMinLevel').value = minLv;
        var tierCon = tierConcurrency !== null && tierConcurrency !== undefined ? String(tierConcurrency) : '';
        document.getElementById('editTierConcurrencyText').value = tierCon;
        document.getElementById('editTierConcurrency').value = tierCon;

        var raw = (inputTypes === null || inputTypes === undefined ? '' : String(inputTypes)).toLowerCase();
        var arr = [];
        if (raw.indexOf('image') >= 0) arr.push('image');
        if (raw.indexOf('text') >= 0 || arr.length === 0) arr.push('text');
        arr.sort();
        window.mdEditState.input = arr;
        document.getElementById('editInputTypes').value = arr.join(',');
        mdEditRenderInput();

        var lv = (reasoningLevel === null || reasoningLevel === undefined ? '' : String(reasoningLevel)).toLowerCase();
        var block = document.getElementById('editReasoningBlock');
        block.setAttribute('data-reasoning-level', lv);
        window.mdInitReasoningBlock(block);
        mdEditSyncHeader();
        mdToggleDialog('editModelDialog');
    };
})();
</script>
@endsection