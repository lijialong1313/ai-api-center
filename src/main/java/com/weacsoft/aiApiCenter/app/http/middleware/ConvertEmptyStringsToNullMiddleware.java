package com.weacsoft.aiApiCenter.app.http.middleware;

import com.weacsoft.jaravel.vendor.springboot.annotation.MiddlewareAlias;

/**
 * 全局中间件：空字符串转 null。
 * <p>
 * 与 {@link TrimStringsMiddleware} 配合，让控制器里 {@code request.input("x") != null}
 * 就能可靠表达「用户填了值」，不用再叠一层 {@code isBlank()} 判断。
 * <p>
 * 例外（不做转换，保留空串语义）：{@code label}（Key 名称）、{@code defaultModel} /
 * {@code protocol}（后端主模型 / 协议）。这些字段界面上是「留空=清空 / 默认」，
 * 若被全局转成 null，服务层就分不清「没传（不改）」与「传了空串（清空）」，
 * 清空功能会静默失效。vendor 默认例外只有密码三项，这里显式追加。
 * <p>
 * 注意 {@code apiKey} <b>不在</b>例外里：后端编辑表单留空 Key 会被转成 null＝不改，
 * 避免「只改别的字段、Key 框没填」把已存 Key 抹掉（用户 2026-12-24 急报）。
 * 清空 Key 走界面上的显式「删除 API key」按钮（提交 clearApiKey=1，控制器据此传空串）。
 */
@MiddlewareAlias("nullEmpty")
public class ConvertEmptyStringsToNullMiddleware
        extends com.weacsoft.jaravel.vendor.http.middleware.ConvertEmptyStringsToNull {

    /**
     * 在 vendor 默认例外（密码字段）基础上追加「留空=清空 / 留空=关」语义的字段。
     * <p>
     * 卡片式模型配置（{@code updateCardConfig}）里 {@code displayName} /
     * {@code inputTypes} / {@code reasoningLevel} 也是「留空=清空」语义：界面把字段
     * 渲染为空串提交，服务层靠 {@code != null} 区分「不改」与「清空」。若被全局转成
     * null，清空功能会静默失效（保存空值后重开仍显示旧值），故与 {@code apiKey} 等同列例外。
     */
    @Override
    protected String[] except() {
        String[] base = super.except();
        String[] extra = {"label", "defaultModel", "protocol",
                "displayName", "inputTypes", "reasoningLevel"};
        String[] merged = new String[base.length + extra.length];
        System.arraycopy(base, 0, merged, 0, base.length);
        System.arraycopy(extra, 0, merged, base.length, extra.length);
        return merged;
    }
}
