@extends('admin.layout')

@section('title', 'API Key 管理')

@section('content')
@if(isset($newKey) && $newKey != null)
{{-- 一次性明文提示卡：复制后「知道了」即隐藏（仅前端隐藏，明文仍在 URL 中，刷新会再出现） --}}
<div class="md-card" id="newKeyCard" style="border:1px solid var(--md-warning)">
    <div class="md-banner md-banner--warn" style="margin-bottom:12px">
        <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M1 21h22L12 2 1 21zm12-3h-2v-2h2v2zm0-4h-2v-4h2v4z"/></svg>
        <div><strong>新 Key 已生成。</strong>请立即复制保存，列表中将不再完整显示此明文。</div>
    </div>
    <div style="display:flex;align-items:center;gap:10px;flex-wrap:wrap">
        <span class="mono" id="newKeyValue" style="user-select:all;word-break:break-all">{{ $newKey }}</span>
        <button type="button" class="md-btn md-btn--sm md-btn--tonal" onclick="mdCopy('{{ $newKey }}')">
            <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M16 1H4c-1.1 0-2 .9-2 2v14h2V3h12V1zm3 4H8c-1.1 0-2 .9-2 2v14c0 1.1.9 2 2 2h11c1.1 0 2-.9 2-2V7c0-1.1-.9-2-2-2zm0 16H8V7h11v14z"/></svg>
            复制
        </button>
        <mdui-button variant="text" onclick="document.getElementById('newKeyCard').style.display='none'">知道了</mdui-button>
    </div>
</div>
@endif

@if(isset($message) && $message != null && $message != '')
<div class="md-banner md-banner--info" style="margin-bottom:12px">
    <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm1 15h-2v-6h2v6zm0-8h-2V7h2v2z"/></svg>
    <div>{{ $message }}</div>
</div>
@endif

<div class="md-card">
    <div class="md-card-header">
        <div>
            <h2 class="md-card-title">API Key</h2>
            <div class="md-hint" style="margin-top:4px">管理网关访问凭证：权重决定分配份额，等级决定可用后端层级，会话并发限制同一 Key 的并行请求数。</div>
            <div class="md-hint" style="margin-top:2px">配额与限速：日 token 配额与 RPM / TPM 阈值均为 0 表示不限；超限返回 429（限速在准入之后检查，不占准入槽位）。</div>
            <div class="md-hint" style="margin-top:2px">上下文上限（token）：留空或 0 = 不限，控制该 Key 可选的最大上下文档位；仅管理端可配置；用户端不可见后端与并发档位。</div>
        </div>
        <div style="display:flex;align-items:center;gap:10px">
            <span class="md-chip md-chip--neutral">共 {{ $keyTotal }} 个</span>
            {{-- W247：删 icon="add"——mdui-button 的 icon 属性依赖 Material Icons 字体，离线包没带，
                 图标名会 fallback 成可见文字「add」和手写 svg + 文字叠在一起。保留手写 svg。 --}}
            <mdui-button variant="filled" onclick="mdToggleDialog('createKeyDialog')">
                <svg viewBox="0 0 24 24" aria-hidden="true" style="width:18px;height:18px;fill:currentColor"><path d="M19 13h-6v6h-2v-6H5v-2h6V5h2v6h6v2z"/></svg>
                新建 API Key
            </mdui-button>
        </div>
    </div>
</div>

@if($keyTotal > 0)
<div class="md-table-wrap">
    <table class="md-table">
        <thead>
        <tr>
            <th>名称</th>
            <th>Key</th>
            <th>权重</th>
            <th>等级</th>
            <th>会话并发</th>
            <th>上下文上限</th>
            <th>配额 / 限速</th>
            <th>状态</th>
            <th>最近使用</th>
            <th style="text-align:right">操作</th>
        </tr>
        </thead>
        <tbody>
        @foreach($keys as $key)
        <tr>
            <td>
                @if($key->getLabel() == null)
                <span class="muted">—</span>
                @else
                {{ $key->getLabel() }}
                @endif
            </td>
            <td>
                @if($key->hasKeyValue())
                {{-- 明文保留在 data-full（沿用旧模板机制），默认显示打码值 --}}
                {{-- W247：原 word-break:break-all 在窄列（auto 布局分配一字宽）里竖排 40+ 行；
                     改 nowrap + max-width + ellipsis，单行截断，全文看 title，复制按钮走 data-full 不受截断影响 --}}
                <div style="display:flex;align-items:center;gap:2px;min-width:0">
                    <span class="mono" id="key-{{ $key->getId() }}"
                          data-full="{{ $key->getKeyValue() }}"
                          data-masked="{{ $key->maskedKeyValue() }}"
                          data-showing="0"
                          title="{{ $key->maskedKeyValue() }}"
                          style="white-space:nowrap;overflow:hidden;text-overflow:ellipsis;max-width:180px">{{ $key->maskedKeyValue() }}</span>
                    <button type="button" class="md-icon-btn md-icon-btn--sm" title="显示 / 隐藏明文" aria-label="显示或隐藏明文"
                            onclick="mdToggleKeyValue({{ $key->getId() }}, this)">
                        <svg class="md-eye-on" viewBox="0 0 24 24" aria-hidden="true"><path d="M12 4.5C7 4.5 2.73 7.61 1 12c1.73 4.39 6 7.5 11 7.5s9.27-3.11 11-7.5c-1.73-4.39-6-7.5-11-7.5zM12 17c-2.76 0-5-2.24-5-5s2.24-5 5-5 5 2.24 5 5-2.24 5-5 5zm0-8c-1.66 0-3 1.34-3 3s1.34 3 3 3 3-1.34 3-3-1.34-3-3-3z"/></svg>
                        <svg class="md-eye-off" viewBox="0 0 24 24" aria-hidden="true" style="display:none"><path d="M12 7c2.76 0 5 2.24 5 5 0 .65-.13 1.26-.36 1.83l2.92 2.92c1.51-1.26 2.7-2.89 3.43-4.75-1.73-4.39-6-7.5-11-7.5-1.4 0-2.74.25-3.98.7l2.16 2.16C10.74 7.13 11.35 7 12 7zM2 4.27l2.28 2.28.46.46C3.08 8.3 1.78 10.02 1 12c1.73 4.39 6 7.5 11 7.5 1.55 0 3.03-.3 4.38-.84l.42.42L19.73 22 21 20.73 3.27 3 2 4.27zM7.53 9.8l1.55 1.55c-.05.21-.08.43-.08.65 0 1.66 1.34 3 3 3 .22 0 .44-.03.65-.08l1.55 1.55c-.67.33-1.41.53-2.2.53-2.76 0-5-2.24-5-5 0-.79.2-1.53.53-2.2zm4.31-.78l3.15 3.15.02-.16c0-1.66-1.34-3-3-3l-.17.01z"/></svg>
                    </button>
                    <button type="button" class="md-icon-btn md-icon-btn--sm" title="复制完整 Key" aria-label="复制完整 Key"
                            onclick="mdCopy(document.getElementById('key-{{ $key->getId() }}').dataset.full)">
                        <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M16 1H4c-1.1 0-2 .9-2 2v14h2V3h12V1zm3 4H8c-1.1 0-2 .9-2 2v14c0 1.1.9 2 2 2h11c1.1 0 2-.9 2-2V7c0-1.1-.9-2-2-2zm0 16H8V7h11v14z"/></svg>
                    </button>
                </div>
                @else
                <span class="muted mono" style="font-size:12px">{{ $key->getKeyPrefix() }}…（旧数据无明文）</span>
                @endif
            </td>
            <td><span class="md-chip">{{ $key->getWeight() }}</span></td>
            <td><span class="md-chip">{{ $key->getLevel() }}</span></td>
            <td><span class="md-chip">{{ $key->getConcurrency() }}</span></td>
            <td>
                @if(isset($keyCtxLabels[$key->getId()]))
                <span class="md-chip md-chip--primary">{{ $keyCtxLabels[$key->getId()] }} token</span>
                @else
                <span class="muted">不限</span>
                @endif
            </td>
            <td>
                {{-- 三阈值摘要：日配额 / RPM / TPM，0=不限显示「不限」 --}}
                <div class="md-hint" style="line-height:1.5">
                    日 {{ $key->getQuotaTokens() > 0 ? $key->getQuotaTokens() : '不限' }} ·
                    RPM {{ $key->getRpmLimit() > 0 ? $key->getRpmLimit() : '不限' }} ·
                    TPM {{ $key->getTpmLimit() > 0 ? $key->getTpmLimit() : '不限' }}
                </div>
            </td>
            <td>
                {{-- 服务端 toggle 是「翻转」语义：复选框只反映当前状态，翻转由服务端完成 --}}
                <form method="post" action="/admin/api-keys/toggle">
                    <input type="hidden" name="id" value="{{ $key->getId() }}">
                    <label class="md-switch" title="{{ $key->getEnabled() ? '点击停用' : '点击启用' }}">
                        <input type="checkbox" @if($key->getEnabled())checked@endif onchange="this.form.submit()">
                        <span class="md-switch-track"></span>
                    </label>
                </form>
            </td>
            <td class="muted">{{ $key->getLastUsedAt() == null ? '从未' : $key->getLastUsedAt() }}</td>
            <td>
                <div class="md-cell-actions">
                    <button type="button" class="md-icon-btn md-icon-btn--sm" title="编辑" aria-label="编辑 Key"
                            onclick="mdToggleDialog('editKeyDialog-{{ $key->getId() }}')">
                        <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M3 17.25V21h3.75L17.81 9.94l-3.75-3.75L3 17.25zM20.71 7.04c.39-.39.39-1.02 0-1.41l-2.34-2.34c-.39-.39-1.02-.39-1.41 0l-1.83 1.83 3.75 3.75 1.83-1.83z"/></svg>
                    </button>
                    <form method="post" action="/admin/api-keys/regenerate" id="regenForm-{{ $key->getId() }}">
                        <input type="hidden" name="id" value="{{ $key->getId() }}">
                        <button type="button" class="md-icon-btn md-icon-btn--sm" title="重新生成" aria-label="重新生成 Key"
                                onclick="mdConfirm('重新生成后旧 Key 立即失效，客户端必须更新为新 Key。确定继续？').then(function (ok) { if (ok) document.getElementById('regenForm-{{ $key->getId() }}').submit(); })">
                            <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M17.65 6.35C16.2 4.9 14.21 4 12 4c-4.42 0-7.99 3.58-8 8s3.58 8 8 8c3.73 0 6.84-2.55 7.73-6h-2.08c-.82 2.33-3.04 4-5.65 4-3.31 0-6-2.69-6-6s2.69-6 6-6c1.66 0 3.14.69 4.22 1.78L13 11h7V4l-2.35 2.35z"/></svg>
                        </button>
                    </form>
                    <form method="post" action="/admin/api-keys/delete" id="delKeyForm-{{ $key->getId() }}">
                        <input type="hidden" name="id" value="{{ $key->getId() }}">
                        <button type="button" class="md-icon-btn md-icon-btn--sm md-icon-btn--danger" title="删除" aria-label="删除 Key"
                                onclick="mdConfirm('删除后使用该 Key 的客户端将收到 401，且不可恢复。确定删除？').then(function (ok) { if (ok) document.getElementById('delKeyForm-{{ $key->getId() }}').submit(); })">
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
    <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12.65 10C11.83 7.67 9.61 6 7 6c-3.31 0-6 2.69-6 6s2.69 6 6 6c2.61 0 4.83-1.67 5.65-4H17v4h4v-4h2v-4H12.65zM7 14c-1.1 0-2-.9-2-2s.9-2 2-2 2 .9 2 2-.9 2-2 2z"/></svg>
    <div class="md-empty-title">还没有 API Key</div>
    <div class="md-empty-sub">创建第一个 Key，客户端即可通过本服务接入 vLLM 后端。</div>
    <div style="margin-top:16px">
        <mdui-button variant="filled" onclick="mdToggleDialog('createKeyDialog')">
            <svg viewBox="0 0 24 24" aria-hidden="true" style="width:18px;height:18px;fill:currentColor"><path d="M19 13h-6v6h-2v-6H5v-2h6V5h2v6h6v2z"/></svg>
            新建 API Key
        </mdui-button>
    </div>
</div>
@endif

{{-- 新建对话框 --}}
<div class="md-dialog-overlay" id="createKeyDialog">
    <div class="md-dialog" role="dialog" aria-modal="true">
        <div class="md-dialog-title">新建 API Key</div>
        <form method="post" action="/admin/api-keys">
            <div class="md-dialog-body" style="margin-bottom:0">
                <div class="md-field">
                    <label for="newKeyLabel">名称 / 用途</label>
                    <mdui-text-field name="label" placeholder="例如：教务系统、算法组-DSH" required variant="outlined"></mdui-text-field>
                    <div class="md-hint">便于识别的名称</div>
                </div>
                <div class="md-field--grid">
                    <div class="md-field">
                        <label for="newKeyWeight">权重</label>
                        <mdui-text-field name="weight" type="number" value="1" min="0" max="9" variant="outlined"></mdui-text-field>
                        <div class="md-hint">0-9，越大分到越多；0=无额外份额（仍可调度）</div>
                    </div>
                    <div class="md-field">
                        <label for="newKeyLevel">等级</label>
                        <mdui-text-field name="level" type="number" value="0" min="0" max="99" variant="outlined"></mdui-text-field>
                        <div class="md-hint">后端等级门槛：只能使用 min_level ≤ 该值的后端</div>
                    </div>
                    <div class="md-field md-field--full">
                        <label for="newKeyConcurrency">会话并发</label>
                        <mdui-text-field name="concurrency" type="number" value="1" min="1" max="32" variant="outlined"></mdui-text-field>
                        <div class="md-hint">同一会话最大在途请求数，默认 1 即串行</div>
                    </div>
                    <div class="md-field">
                        <label for="newKeyQuota">日 token 配额</label>
                        <mdui-text-field name="quotaTokens" type="number" value="0" min="0" variant="outlined"></mdui-text-field>
                        <div class="md-hint">当日 prompt+completion 累计上限，0=不限；超限 429</div>
                    </div>
                    <div class="md-field">
                        <label for="newKeyRpm">RPM（每分钟请求数）</label>
                        <mdui-text-field name="rpmLimit" type="number" value="0" min="0" variant="outlined"></mdui-text-field>
                        <div class="md-hint">每分钟请求数上限，0=不限；超限 429</div>
                    </div>
                    <div class="md-field md-field--full">
                        <label for="newKeyTpm">TPM（每分钟 token 数）</label>
                        <mdui-text-field name="tpmLimit" type="number" value="0" min="0" variant="outlined"></mdui-text-field>
                        <div class="md-hint">每分钟 token 数上限，0=不限；超限 429</div>
                    </div>
                    <div class="md-field md-field--full">
                        <label for="newKeyMaxContext">上下文上限（token）</label>
                        <mdui-text-field name="maxContextLength" type="number" min="0" placeholder="留空或 0 = 不限" variant="outlined"></mdui-text-field>
                        <div class="md-hint">选档时只考虑 context_length ≤ 该值的模型档位；仅管理端可配置，用户端不可见后端与并发档位</div>
                    </div>
                </div>
            </div>
            <div class="md-dialog-actions">
                <mdui-button variant="text" onclick="mdToggleDialog('createKeyDialog')">取消</mdui-button>
                <mdui-button type="submit" variant="filled">生成 Key</mdui-button>
            </div>
        </form>
    </div>
</div>

{{-- 每行编辑对话框（不提交 enabled：服务端 null 语义 = 不改动，启停走表格开关） --}}
@foreach($keys as $key)
<div class="md-dialog-overlay" id="editKeyDialog-{{ $key->getId() }}">
    <div class="md-dialog" role="dialog" aria-modal="true">
        <div class="md-dialog-title">编辑 API Key</div>
        <form method="post" action="/admin/api-keys/update">
            <input type="hidden" name="id" value="{{ $key->getId() }}">
            <div class="md-dialog-body" style="margin-bottom:0">
                <div class="md-field">
                    <label>名称 / 用途</label>
                    <mdui-text-field name="label" value="{{ $key->getLabel() }}" placeholder="未命名" variant="outlined"></mdui-text-field>
                    <div class="md-hint">便于识别的名称</div>
                </div>
                <div class="md-field--grid">
                    <div class="md-field">
                        <label>权重</label>
                        <mdui-text-field name="weight" type="number" value="{{ $key->getWeight() }}" min="0" max="9" variant="outlined"></mdui-text-field>
                        <div class="md-hint">0-9，越大分到越多；0=无额外份额（仍可调度）</div>
                    </div>
                    <div class="md-field">
                        <label>等级</label>
                        <mdui-text-field name="level" type="number" value="{{ $key->getLevel() }}" min="0" max="99" variant="outlined"></mdui-text-field>
                        <div class="md-hint">后端等级门槛：只能使用 min_level ≤ 该值的后端</div>
                    </div>
                    <div class="md-field md-field--full">
                        <label>会话并发</label>
                        <mdui-text-field name="concurrency" type="number" value="{{ $key->getConcurrency() }}" min="1" max="32" variant="outlined"></mdui-text-field>
                        <div class="md-hint">同一会话最大在途请求数，默认 1 即串行</div>
                    </div>
                    <div class="md-field">
                        <label>日 token 配额</label>
                        <mdui-text-field name="quotaTokens" type="number" value="{{ $key->getQuotaTokens() }}" min="0" variant="outlined"></mdui-text-field>
                        <div class="md-hint">当日 prompt+completion 累计上限，0=不限；超限 429</div>
                    </div>
                    <div class="md-field">
                        <label>RPM（每分钟请求数）</label>
                        <mdui-text-field name="rpmLimit" type="number" value="{{ $key->getRpmLimit() }}" min="0" variant="outlined"></mdui-text-field>
                        <div class="md-hint">每分钟请求数上限，0=不限；超限 429</div>
                    </div>
                    <div class="md-field md-field--full">
                        <label>TPM（每分钟 token 数）</label>
                        <mdui-text-field name="tpmLimit" type="number" value="{{ $key->getTpmLimit() }}" min="0" variant="outlined"></mdui-text-field>
                        <div class="md-hint">每分钟 token 数上限，0=不限；超限 429</div>
                    </div>
                    <div class="md-field md-field--full">
                        <label>上下文上限（token）</label>
                        <mdui-text-field name="maxContextLength" type="number" value="{{ $key->getMaxContextLength() }}" min="0" placeholder="留空或 0 = 不限" variant="outlined"></mdui-text-field>
                        <div class="md-hint">留空或填 0 表示不限；仅管理端可配置，用户端不可见后端与并发档位</div>
                    </div>
                </div>
            </div>
            <div class="md-dialog-actions">
                <mdui-button variant="text" onclick="mdToggleDialog('editKeyDialog-{{ $key->getId() }}')">取消</mdui-button>
                <mdui-button type="submit" variant="filled">保存</mdui-button>
            </div>
        </form>
    </div>
</div>
@endforeach

<script>
    /**
     * 在打码与明文之间切换（沿用旧模板 data-full / data-masked 机制）。
     * navigator.clipboard 仅在 secure context 可用，复制统一走布局提供的 mdCopy（内含回退）。
     */
    function mdToggleKeyValue(id, btn) {
        var el = document.getElementById('key-' + id);
        if (!el) { return; }
        var showing = el.dataset.showing === '1';
        el.textContent = showing ? el.dataset.masked : el.dataset.full;
        // W247：title 跟内容走，截断时悬浮能看到当前显示的完整值
        el.title = el.textContent;
        el.dataset.showing = showing ? '0' : '1';
        var on = btn.querySelector('.md-eye-on');
        var off = btn.querySelector('.md-eye-off');
        if (on) { on.style.display = showing ? '' : 'none'; }
        if (off) { off.style.display = showing ? 'none' : ''; }
    }
</script>
@endsection
