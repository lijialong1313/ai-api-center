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
                  onsubmit="return mdConfirm('自动汇总所有 GPU 后端探测到的模型并批量注册（默认未定价、启用；已存在的跳过）。确定继续？','一键自动创建').then(function(ok){ if(ok) document.getElementById('autoCreateForm').submit(); })">
                <button type="submit" class="md-btn md-btn--tonal" id="autoCreateBtn">
                    <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M19 13h-6v6h-2v-6H5v-2h6V5h2v6h6v2z"/></svg>
                    自动创建全部探测模型
                </button>
            </form>
            <button type="button" class="md-btn" onclick="mdToggleDialog('createModelDialog')">
                <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M19 13h-6v6h-2v-6H5v-2h6V5h2v6h6v2z"/></svg>
                添加模型
            </button>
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
            <th>7 天用量</th>
            <th>7 天费用</th>
            <th>状态</th>
            <th style="text-align:right">操作</th>
        </tr>
        </thead>
        <tbody>
        @if(empty($models))
        <tr><td colspan="10" style="text-align:center;padding:40px 0;color:var(--md-on-surface-variant)">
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
                @if($m->getInputTypes() != null && !$m->getInputTypes().isBlank())
                <span class="md-chip md-chip--neutral">{{ $m->getInputTypes() }}</span>
                @else
                <span class="md-chip md-chip--neutral">text</span>
                @endif
            </td>
            <td>
                @if($m->getReasoningLevel() != null && !$m->getReasoningLevel().isBlank() && $m->getReasoningLevel() != 'off')
                <span class="md-chip md-chip--warn">{{ $m->getReasoningLevel() }}</span>
                @else
                <span class="muted">关</span>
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
                        onclick="mdOpenEditModel({{ $m->getId() }}, '{{ $m->getModelName() }}', '{{ $m->getDisplayName() ?: '' }}', {{ $m->getPromptPricePerM() !== null ? $m->getPromptPricePerM() : 'null' }}, {{ $m->getCompletionPricePerM() !== null ? $m->getCompletionPricePerM() : 'null' }}, '{{ $m->resolvedCurrency() }}', {{ $m->getContextLength() !== null ? $m->getContextLength() : 'null' }}, {{ $m->getMaxOutputTokens() !== null ? $m->getMaxOutputTokens() : 'null' }}, '{{ $m->getInputTypes() ?: '' }}', '{{ $m->getReasoningLevel() ?: '' }}', {{ $m->isEnabled() ? 'true' : 'false' }})">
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
                    <label class="md-label">输入类型</label>
                    <input type="text" name="inputTypes" class="md-input" placeholder="text 或 text,image">
                </div>
                <div class="md-field">
                    <label class="md-label">推理档位</label>
                    <select name="reasoningLevel" class="md-select">
                        <option value="">关</option>
                        <option value="off">关（off）</option>
                        <option value="minimal">极低（minimal）</option>
                        <option value="low">低（low）</option>
                        <option value="medium">中（medium）</option>
                        <option value="high">高（high）</option>
                        <option value="xhigh">超高（xhigh）</option>
                        <option value="max">最大（max）</option>
                    </select>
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
                <button type="submit" class="md-btn">创建</button>
            </div>
        </form>
    </div>
</div>

{{-- 编辑模型对话框 --}}
<div id="editModelDialog" class="md-dialog-overlay">
    <div class="md-dialog">
        <h3 class="md-dialog-title">编辑模型</h3>
        <form method="post" action="/admin/models/update" id="editModelForm">
            <input type="hidden" name="id" id="editModelId">
            <div class="md-field md-field--grid">
                <div class="md-field md-field--full">
                    <label class="md-label">模型名</label>
                    <input type="text" class="md-input" id="editModelName" disabled>
                </div>
                <div class="md-field">
                    <label class="md-label">展示名</label>
                    <input type="text" name="displayName" class="md-input" id="editDisplayName">
                </div>
                <div class="md-field">
                    <label class="md-label">输入单价（每百万 token）</label>
                    <input type="number" name="promptPricePerM" class="md-input" step="0.01" min="0" id="editPromptPrice">
                </div>
                <div class="md-field">
                    <label class="md-label">输出单价（每百万 token）</label>
                    <input type="number" name="completionPricePerM" class="md-input" step="0.01" min="0" id="editCompletionPrice">
                </div>
                <div class="md-field">
                    <label class="md-label">币种</label>
                    <select name="currency" class="md-select" id="editCurrency">
                        <option value="CNY">CNY（人民币）</option>
                        <option value="USD">USD（美元）</option>
                    </select>
                </div>
                <div class="md-field">
                    <label class="md-label">上下文长度</label>
                    <input type="number" name="contextLength" class="md-input" step="1" min="0" id="editContextLength">
                </div>
                <div class="md-field">
                    <label class="md-label">最大输出</label>
                    <input type="number" name="maxOutputTokens" class="md-input" step="1" min="0" id="editMaxOutput">
                </div>
                <div class="md-field">
                    <label class="md-label">输入类型</label>
                    <input type="text" name="inputTypes" class="md-input" id="editInputTypes" placeholder="text 或 text,image">
                </div>
                <div class="md-field">
                    <label class="md-label">推理档位</label>
                    <select name="reasoningLevel" class="md-select" id="editReasoningLevel">
                        <option value="">关</option>
                        <option value="off">关（off）</option>
                        <option value="minimal">极低（minimal）</option>
                        <option value="low">低（low）</option>
                        <option value="medium">中（medium）</option>
                        <option value="high">高（high）</option>
                        <option value="xhigh">超高（xhigh）</option>
                        <option value="max">最大（max）</option>
                    </select>
                </div>
                <div class="md-field md-field--full">
                    <label class="md-switch">
                        <input type="checkbox" name="enabled" value="1" id="editEnabled">
                        <span class="md-switch-track"></span>
                        <span style="margin-left:8px">启用（参与调度与计费）</span>
                    </label>
                </div>
            </div>
            <div class="md-dialog-actions">
                <button type="button" class="md-btn md-btn--text" onclick="mdToggleDialog('editModelDialog')">取消</button>
                <button type="submit" class="md-btn">保存</button>
            </div>
        </form>
    </div>
</div>

<script>
function mdOpenEditModel(id, name, displayName, promptPrice, completionPrice, currency, contextLength, maxOutput, inputTypes, reasoningLevel, enabled) {
    document.getElementById('editModelId').value = id;
    document.getElementById('editModelName').value = name;
    document.getElementById('editDisplayName').value = displayName || '';
    document.getElementById('editPromptPrice').value = promptPrice !== null ? promptPrice : '';
    document.getElementById('editCompletionPrice').value = completionPrice !== null ? completionPrice : '';
    document.getElementById('editCurrency').value = currency || 'CNY';
    document.getElementById('editContextLength').value = contextLength !== null ? contextLength : '';
    document.getElementById('editMaxOutput').value = maxOutput !== null ? maxOutput : '';
    document.getElementById('editInputTypes').value = inputTypes || '';
    document.getElementById('editReasoningLevel').value = reasoningLevel || '';
    document.getElementById('editEnabled').checked = enabled;
    mdToggleDialog('editModelDialog');
}
</script>
@endsection