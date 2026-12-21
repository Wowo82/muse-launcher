package com.seekstars.muselauncher;

import org.json.JSONObject;

/**
 * Muse 账号燃料桥接脚本 & 沙箱插件宿主 API（window.MusePluginHost）生成器。
 * 纯 Java 实现，零 Android 依赖，便于单元测试验证脚本契约与文本解析逻辑。
 *
 * 原则：
 * - 仅在用户主动运行插件且发起真实 Muse 对话时按需注入，闲置与关闭插件后零常驻监听；
 * - 插件 WebView 永远接触不到 muse.ai 的 Cookie、账号令牌或代理凭据，仅能收发当前一轮文本；
 * - 支持多级 DOM 提取（语义属性 → 用户气泡后序内容提取 → 通用消息容器）+ 网络流追踪，
 *   并在异常时输出结构化诊断信息以便实机调试。
 */
public final class MuseFuelHelper {

    public static final String FUEL_SCRIPT_VERSION = "1.2-fuel";
    public static final String HOST_SHIM_VERSION = "1.1-host";

    private MuseFuelHelper() {
    }

    /** 构造注入到所选燃料账号 muse.ai WebView 的按需桥接脚本（幂等）。 */
    public static String buildFuelBridgeScript() {
        StringBuilder sb = new StringBuilder(14000);
        sb.append("(function(){\n");
        sb.append("  'use strict';\n");
        sb.append("  var VERSION = '").append(FUEL_SCRIPT_VERSION).append("';\n");
        sb.append("  if (window.__museFuelBridge && window.__museFuelBridge.version === VERSION) return;\n");
        sb.append("  if (window.__museFuelBridge && typeof window.__museFuelBridge.stop === 'function') {\n");
        sb.append("    try { window.__museFuelBridge.stop(); } catch (e) {}\n");
        sb.append("  }\n\n");

        sb.append("  var RE_STOP = /^(stop|stop generating|停止|停止生成|取消生成|abort)$/i;\n");
        sb.append("  var RE_SEND = /(send|submit|发送|提交|arrow-up|paper-plane)/i;\n");
        sb.append("  var RE_NEW_CHAT = /(new chat|new conversation|新对话|新建对话|新会话|开启新对话)/i;\n");
        sb.append("  var RE_IGNORE_URL = /\\.(js|css|png|jpg|jpeg|webp|svg|woff2?|ico|map)(\\?|$)|telemetry|analytics|beacon|metrics|heartbeat|favicon/i;\n");
        sb.append("  var RE_UI_NOISE = /^(copy|copied|复制|已复制|重试|retry|regenerate|重新生成|share|分享|like|dislike|good|bad|赞|踩|edit|编辑|thinking|思考中\\.?\\.?\\.?|searching|搜索中\\.?\\.?\\.?)$/i;\n\n");

        sb.append("  var inFlightStreams = 0;\n");
        sb.append("  var sawStreamDuringReq = false;\n");
        sb.append("  var lastStreamAt = 0;\n");
        sb.append("  var activeReq = null;\n\n");

        sb.append("  function norm(s) {\n");
        sb.append("    return (s || '').replace(/\\r\\n/g, '\\n').replace(/[ \\t]+/g, ' ').replace(/\\n{3,}/g, '\\n\\n').trim();\n");
        sb.append("  }\n");
        sb.append("  function compact(s) { return (s || '').replace(/\\s+/g, ' ').trim(); }\n\n");

        sb.append("  function emit(payload) {\n");
        sb.append("    try {\n");
        sb.append("      var raw = JSON.stringify(payload);\n");
        sb.append("      if (window.MuseFuelNative && typeof window.MuseFuelNative.onFuelEvent === 'function') {\n");
        sb.append("        window.MuseFuelNative.onFuelEvent(raw);\n");
        sb.append("      }\n");
        sb.append("    } catch (e) {}\n");
        sb.append("  }\n\n");

        sb.append("  function isMuseApiUrl(url) {\n");
        sb.append("    if (!url || typeof url !== 'string' || RE_IGNORE_URL.test(url)) return false;\n");
        sb.append("    if (url.charAt(0) === '/') return true;\n");
        sb.append("    try {\n");
        sb.append("      var h = (new URL(url, window.location.href).hostname || '').toLowerCase();\n");
        sb.append("      return h === 'muse.ai' || h.endsWith('.muse.ai') || h === 'meta.ai' || h.endsWith('.meta.ai');\n");
        sb.append("    } catch (e) { return false; }\n");
        sb.append("  }\n\n");

        sb.append("  function wrapNetworkOnce() {\n");
        sb.append("    if (window.__museFuelNetWrapped) return;\n");
        sb.append("    window.__museFuelNetWrapped = true;\n");
        sb.append("    if (typeof window.fetch === 'function') {\n");
        sb.append("      var origFetch = window.fetch;\n");
        sb.append("      window.fetch = function(input, init) {\n");
        sb.append("        var url = typeof input === 'string' ? input : (input && input.url) || '';\n");
        sb.append("        var method = ((init && init.method) || (input && input.method) || 'GET').toUpperCase();\n");
        sb.append("        var track = !!activeReq && method === 'POST' && isMuseApiUrl(url);\n");
        sb.append("        var done = false;\n");
        sb.append("        function endHeader() {\n");
        sb.append("          if (done) return; done = true;\n");
        sb.append("          inFlightStreams = Math.max(0, inFlightStreams - 1);\n");
        sb.append("          lastStreamAt = Date.now();\n");
        sb.append("        }\n");
        sb.append("        if (track) {\n");
        sb.append("          inFlightStreams += 1;\n");
        sb.append("          sawStreamDuringReq = true;\n");
        sb.append("          lastStreamAt = Date.now();\n");
        sb.append("        }\n");
        sb.append("        var p = origFetch.apply(this, arguments);\n");
        sb.append("        if (!track) return p;\n");
        sb.append("        return p.then(function(resp) {\n");
        sb.append("          endHeader();\n");
        sb.append("          try {\n");
        sb.append("            var body = resp && resp.body;\n");
        sb.append("            if (body && !body.__museFuelReader && typeof body.getReader === 'function') {\n");
        sb.append("              body.__museFuelReader = true;\n");
        sb.append("              var origGetReader = body.getReader;\n");
        sb.append("              body.getReader = function() {\n");
        sb.append("                var reader = origGetReader.apply(this, arguments);\n");
        sb.append("                if (!reader || reader.__museFuelProxied) return reader;\n");
        sb.append("                reader.__museFuelProxied = true;\n");
        sb.append("                var rActive = true;\n");
        sb.append("                inFlightStreams += 1;\n");
        sb.append("                sawStreamDuringReq = true;\n");
        sb.append("                lastStreamAt = Date.now();\n");
        sb.append("                function finishR() {\n");
        sb.append("                  if (!rActive) return; rActive = false;\n");
        sb.append("                  inFlightStreams = Math.max(0, inFlightStreams - 1);\n");
        sb.append("                  lastStreamAt = Date.now();\n");
        sb.append("                }\n");
        sb.append("                var origRead = reader.read;\n");
        sb.append("                reader.read = function() {\n");
        sb.append("                  lastStreamAt = Date.now();\n");
        sb.append("                  return origRead.apply(this, arguments).then(function(res) {\n");
        sb.append("                    lastStreamAt = Date.now();\n");
        sb.append("                    if (!res || res.done) finishR();\n");
        sb.append("                    return res;\n");
        sb.append("                  }, function(err) { finishR(); throw err; });\n");
        sb.append("                };\n");
        sb.append("                if (typeof reader.cancel === 'function') {\n");
        sb.append("                  var oc = reader.cancel;\n");
        sb.append("                  reader.cancel = function() { finishR(); return oc.apply(this, arguments); };\n");
        sb.append("                }\n");
        sb.append("                if (typeof reader.releaseLock === 'function') {\n");
        sb.append("                  var orl = reader.releaseLock;\n");
        sb.append("                  reader.releaseLock = function() { finishR(); return orl.apply(this, arguments); };\n");
        sb.append("                }\n");
        sb.append("                return reader;\n");
        sb.append("              };\n");
        sb.append("            }\n");
        sb.append("          } catch (e) {}\n");
        sb.append("          return resp;\n");
        sb.append("        }, function(err) { endHeader(); throw err; });\n");
        sb.append("      };\n");
        sb.append("    }\n");
        sb.append("  }\n\n");

        sb.append("  function isVisible(el) {\n");
        sb.append("    if (!el || !el.isConnected || !el.getBoundingClientRect) return false;\n");
        sb.append("    var r = el.getBoundingClientRect();\n");
        sb.append("    if (!r || r.width < 4 || r.height < 4) return false;\n");
        sb.append("    var st = window.getComputedStyle ? window.getComputedStyle(el) : null;\n");
        sb.append("    if (st && (st.display === 'none' || st.visibility === 'hidden' || parseFloat(st.opacity) === 0)) return false;\n");
        sb.append("    return true;\n");
        sb.append("  }\n\n");

        sb.append("  function findComposer() {\n");
        sb.append("    var list = document.querySelectorAll('textarea, [contenteditable=\"true\"][role=\"textbox\"], div[contenteditable=\"true\"], [role=\"textbox\"]');\n");
        sb.append("    var best = null, bestScore = -1e9;\n");
        sb.append("    for (var i = 0; i < list.length; i++) {\n");
        sb.append("      var el = list[i];\n");
        sb.append("      if (!isVisible(el)) continue;\n");
        sb.append("      if (el.disabled || el.readOnly || el.getAttribute('aria-disabled') === 'true') continue;\n");
        sb.append("      if (el.closest && el.closest('aside, nav, [role=\"search\"], header')) continue;\n");
        sb.append("      var r = el.getBoundingClientRect();\n");
        sb.append("      var score = r.width + r.bottom * 0.6;\n");
        sb.append("      if (el.tagName === 'TEXTAREA') score += 120;\n");
        sb.append("      if (el.getAttribute('placeholder') || el.getAttribute('aria-label') || el.getAttribute('data-placeholder')) score += 60;\n");
        sb.append("      if (score > bestScore) { bestScore = score; best = el; }\n");
        sb.append("    }\n");
        sb.append("    return best;\n");
        sb.append("  }\n\n");

        sb.append("  function readComposer(el) {\n");
        sb.append("    if (!el) return '';\n");
        sb.append("    if (el.tagName === 'TEXTAREA' || el.tagName === 'INPUT') return (el.value || '').trim();\n");
        sb.append("    return (el.innerText || el.textContent || '').trim();\n");
        sb.append("  }\n\n");

        sb.append("  function setComposerText(el, text) {\n");
        sb.append("    el.focus();\n");
        sb.append("    if (el.tagName === 'TEXTAREA' || el.tagName === 'INPUT') {\n");
        sb.append("      var proto = el.tagName === 'TEXTAREA' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;\n");
        sb.append("      var desc = Object.getOwnPropertyDescriptor(proto, 'value');\n");
        sb.append("      if (desc && typeof desc.set === 'function') {\n");
        sb.append("        desc.set.call(el, text);\n");
        sb.append("      } else {\n");
        sb.append("        el.value = text;\n");
        sb.append("      }\n");
        sb.append("      try {\n");
        sb.append("        el.dispatchEvent(new InputEvent('input', { bubbles: true, cancelable: true, inputType: 'insertText', data: text }));\n");
        sb.append("      } catch (e) {\n");
        sb.append("        el.dispatchEvent(new Event('input', { bubbles: true }));\n");
        sb.append("      }\n");
        sb.append("      el.dispatchEvent(new Event('change', { bubbles: true }));\n");
        sb.append("      return;\n");
        sb.append("    }\n");
        sb.append("    try {\n");
        sb.append("      var sel = window.getSelection();\n");
        sb.append("      var range = document.createRange();\n");
        sb.append("      range.selectNodeContents(el);\n");
        sb.append("      sel.removeAllRanges();\n");
        sb.append("      sel.addRange(range);\n");
        sb.append("      var ok = false;\n");
        sb.append("      try { ok = document.execCommand('insertText', false, text); } catch (e) {}\n");
        sb.append("      if (!ok || compact(el.textContent) !== compact(text)) {\n");
        sb.append("        el.textContent = text;\n");
        sb.append("        el.dispatchEvent(new Event('input', { bubbles: true }));\n");
        sb.append("      }\n");
        sb.append("    } catch (e) {\n");
        sb.append("      el.textContent = text;\n");
        sb.append("      el.dispatchEvent(new Event('input', { bubbles: true }));\n");
        sb.append("    }\n");
        sb.append("  }\n\n");

        sb.append("  function findSendButton(composer) {\n");
        sb.append("    var scope = composer ? composer.closest('form') : null;\n");
        sb.append("    if (!scope && composer) {\n");
        sb.append("      var p = composer.parentElement;\n");
        sb.append("      for (var d = 0; d < 5 && p; d++) {\n");
        sb.append("        if (p.querySelector && p.querySelector('button, [role=\"button\"]')) { scope = p; }\n");
        sb.append("        var pr = p.getBoundingClientRect ? p.getBoundingClientRect() : null;\n");
        sb.append("        if (pr && pr.height > 260) break;\n");
        sb.append("        p = p.parentElement;\n");
        sb.append("      }\n");
        sb.append("    }\n");
        sb.append("    if (!scope) scope = document;\n");
        sb.append("    var btns = scope.querySelectorAll('button, [role=\"button\"], input[type=\"submit\"]');\n");
        sb.append("    var submitFallback = null;\n");
        sb.append("    var posFallback = null;\n");
        sb.append("    var cr = composer ? composer.getBoundingClientRect() : null;\n");
        sb.append("    var RE_SKIP_BTN = /(attach|upload|file|image|photo|mic|voice|record|附加|附件|文件|上传|图片|语音|麦克风|plus|add|菜单|menu|model|模式|通话|call)/i;\n");
        sb.append("    for (var i = 0; i < btns.length; i++) {\n");
        sb.append("      var b = btns[i];\n");
        sb.append("      if (!isVisible(b) || b.disabled || b.getAttribute('aria-disabled') === 'true') continue;\n");
        sb.append("      var aria = compact(b.getAttribute('aria-label') || b.getAttribute('title') || '');\n");
        sb.append("      var txt = compact(b.textContent);\n");
        sb.append("      var sig = [aria, b.getAttribute('data-testid'), txt, String(b.className || '')].join(' ');\n");
        sb.append("      if (RE_STOP.test(txt) || RE_STOP.test(aria)) continue;\n");
        sb.append("      if (RE_SKIP_BTN.test(sig)) continue;\n");
        sb.append("      if (RE_SEND.test(aria) || RE_SEND.test(txt) || RE_SEND.test(b.getAttribute('data-testid') || '')) return b;\n");
        sb.append("      if (b.type === 'submit' && !submitFallback) submitFallback = b;\n");
        sb.append("      if (cr) {\n");
        sb.append("        var br = b.getBoundingClientRect();\n");
        sb.append("        if (br.left >= cr.left + cr.width * 0.45 && Math.abs(br.top - cr.top) < 160) {\n");
        sb.append("          posFallback = b;\n");
        sb.append("        }\n");
        sb.append("      }\n");
        sb.append("    }\n");
        sb.append("    return submitFallback || posFallback;\n");
        sb.append("  }\n\n");

        sb.append("  function dispatchEnter(el) {\n");
        sb.append("    var evInit = { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true };\n");
        sb.append("    el.dispatchEvent(new KeyboardEvent('keydown', evInit));\n");
        sb.append("    el.dispatchEvent(new KeyboardEvent('keypress', evInit));\n");
        sb.append("    el.dispatchEvent(new KeyboardEvent('keyup', evInit));\n");
        sb.append("  }\n\n");

        sb.append("  function hasStopButton() {\n");
        sb.append("    var btns = document.querySelectorAll('button, [role=\"button\"]');\n");
        sb.append("    for (var i = 0; i < btns.length; i++) {\n");
        sb.append("      var b = btns[i];\n");
        sb.append("      if (!isVisible(b) || b.disabled) continue;\n");
        sb.append("      var t = compact(b.textContent);\n");
        sb.append("      var l = compact(b.getAttribute('aria-label') || b.getAttribute('title') || '');\n");
        sb.append("      if ((t && RE_STOP.test(t)) || (l && RE_STOP.test(l))) return true;\n");
        sb.append("    }\n");
        sb.append("    return false;\n");
        sb.append("  }\n\n");

        sb.append("  function isLikelyLoginWall() {\n");
        sb.append("    var href = (window.location && window.location.href || '').toLowerCase();\n");
        sb.append("    if (href.indexOf('/login') >= 0 || href.indexOf('/signin') >= 0 || href.indexOf('/auth') >= 0) return true;\n");
        sb.append("    if (findComposer()) return false;\n");
        sb.append("    var txt = compact((document.body && document.body.innerText) || '').slice(0, 600);\n");
        sb.append("    return /(sign in|log in|continue with|登录|立即登录|注册)/i.test(txt);\n");
        sb.append("  }\n\n");

        sb.append("  function cleanMessageNodeText(node) {\n");
        sb.append("    if (!node) return '';\n");
        sb.append("    var clone;\n");
        sb.append("    try { clone = node.cloneNode(true); } catch (e) { return norm(node.innerText || node.textContent || ''); }\n");
        sb.append("    var removeSel = 'button, [role=\"button\"], nav, form, textarea, svg, style, script, .sr-only, [class*=\"sr-only\"], [aria-hidden=\"true\"]';\n");
        sb.append("    var junk = clone.querySelectorAll ? clone.querySelectorAll(removeSel) : [];\n");
        sb.append("    for (var i = 0; i < junk.length; i++) {\n");
        sb.append("      if (junk[i].parentNode) junk[i].parentNode.removeChild(junk[i]);\n");
        sb.append("    }\n");
        sb.append("    var raw = norm(clone.innerText || clone.textContent || '');\n");
        sb.append("    raw = raw.replace(/^(助手消息|Assistant message)\\s*[:：]\\s*/i, '').trim();\n");
        sb.append("    if (!raw || RE_UI_NOISE.test(raw)) return '';\n");
        sb.append("    return raw;\n");
        sb.append("  }\n\n");

        sb.append("  function isComposerContainer(el, composer) {\n");
        sb.append("    if (!el || !composer) return false;\n");
        sb.append("    return el === composer || el.contains(composer) || composer.contains(el);\n");
        sb.append("  }\n\n");

        sb.append("  function collectMuseLogItems() {\n");
        sb.append("    var root = document.querySelector('[role=\"log\"]');\n");
        sb.append("    if (!root) return [];\n");
        sb.append("    var nodes = root.querySelectorAll('[data-message-item=\"true\"]');\n");
        sb.append("    var out = [], kept = [];\n");
        sb.append("    for (var i = 0; i < nodes.length; i++) {\n");
        sb.append("      var n = nodes[i];\n");
        sb.append("      var nested = false;\n");
        sb.append("      for (var k = 0; k < kept.length; k++) { if (kept[k].contains(n)) { nested = true; break; } }\n");
        sb.append("      if (nested) continue;\n");
        sb.append("      kept.push(n);\n");
        sb.append("      var id = n.getAttribute('data-message-id') || ('idx_' + i);\n");
        sb.append("      var role = (n.getAttribute('data-message-role') || '').toLowerCase();\n");
        sb.append("      var t = cleanMessageNodeText(n);\n");
        sb.append("      var hasActions = role === 'assistant' && !!n.querySelector('button[aria-label=\"留下心情\"], button[aria-label=\"回复\"], button[aria-label=\"更多选项\"], button[aria-label*=\"React\" i], button[aria-label*=\"More options\" i]');\n");
        sb.append("      out.push({ id: id, role: role, text: t, hasActions: hasActions });\n");
        sb.append("    }\n");
        sb.append("    return out;\n");
        sb.append("  }\n\n");

        sb.append("  function collectStructuredAssistantTexts(composer) {\n");
        sb.append("    var root = document.querySelector('[role=\"log\"]') || document.querySelector('main') || document.body;\n");
        sb.append("    if (!root) return [];\n");
        sb.append("    var sel = '[data-message-role=\"assistant\"], [data-message-author-role=\"assistant\"], [data-author=\"assistant\"], [data-role=\"assistant\"], article[data-testid*=\"assistant\" i], [data-testid*=\"assistant-message\" i]';\n");
        sb.append("    var nodes = root.querySelectorAll(sel);\n");
        sb.append("    var kept = [], texts = [];\n");
        sb.append("    for (var i = 0; i < nodes.length; i++) {\n");
        sb.append("      var n = nodes[i];\n");
        sb.append("      if (!isVisible(n) || isComposerContainer(n, composer)) continue;\n");
        sb.append("      var nested = false;\n");
        sb.append("      for (var k = 0; k < kept.length; k++) { if (kept[k].contains(n)) { nested = true; break; } }\n");
        sb.append("      if (nested) continue;\n");
        sb.append("      kept.push(n);\n");
        sb.append("      var t = cleanMessageNodeText(n);\n");
        sb.append("      if (t) texts.push(t);\n");
        sb.append("    }\n");
        sb.append("    return texts;\n");
        sb.append("  }\n\n");

        sb.append("  function collectGenericBlocks(composer) {\n");
        sb.append("    var root = document.querySelector('main') || document.body;\n");
        sb.append("    if (!root) return [];\n");
        sb.append("    var nodes = root.querySelectorAll('article, [class*=\"markdown\"], [class*=\"prose\"], [data-testid*=\"message\" i], [class*=\"message\"]');\n");
        sb.append("    var kept = [], out = [];\n");
        sb.append("    for (var i = 0; i < nodes.length; i++) {\n");
        sb.append("      var n = nodes[i];\n");
        sb.append("      if (!isVisible(n) || isComposerContainer(n, composer)) continue;\n");
        sb.append("      if (n.closest && n.closest('nav, aside, header, form')) continue;\n");
        sb.append("      var nested = false;\n");
        sb.append("      for (var k = 0; k < kept.length; k++) { if (kept[k].contains(n)) { nested = true; break; } }\n");
        sb.append("      if (nested) continue;\n");
        sb.append("      var t = cleanMessageNodeText(n);\n");
        sb.append("      if (t && t.length >= 2) {\n");
        sb.append("        kept.push(n);\n");
        sb.append("        out.push({ node: n, text: t });\n");
        sb.append("      }\n");
        sb.append("    }\n");
        sb.append("    return out;\n");
        sb.append("  }\n\n");

        sb.append("  function extractReplyAfterUserPrompt(req, composer) {\n");
        sb.append("    var root = document.querySelector('main') || document.body;\n");
        sb.append("    if (!root || !req.fingerprint) return '';\n");
        sb.append("    var all = root.querySelectorAll('article, section, div, p');\n");
        sb.append("    var userNode = null;\n");
        sb.append("    for (var i = all.length - 1; i >= 0; i--) {\n");
        sb.append("      var el = all[i];\n");
        sb.append("      if (!isVisible(el) || isComposerContainer(el, composer)) continue;\n");
        sb.append("      if (el.closest && el.closest('nav, aside, header, form')) continue;\n");
        sb.append("      var txt = compact(el.innerText || el.textContent || '');\n");
        sb.append("      if (!txt || txt.length > req.sentCompact.length + 120) continue;\n");
        sb.append("      if (txt.indexOf(req.fingerprint) >= 0) { userNode = el; break; }\n");
        sb.append("    }\n");
        sb.append("    if (!userNode) return '';\n");
        sb.append("    // 沿父级爬到消息项层级，查找其后兄弟节点中的非输入区文本\n");
        sb.append("    var cur = userNode;\n");
        sb.append("    for (var depth = 0; depth < 7 && cur && cur !== root; depth++) {\n");
        sb.append("      var sib = cur.nextElementSibling;\n");
        sb.append("      var parts = [];\n");
        sb.append("      while (sib) {\n");
        sb.append("        if (isVisible(sib) && !isComposerContainer(sib, composer) && !(sib.closest && sib.closest('form, nav, aside'))) {\n");
        sb.append("          var st = cleanMessageNodeText(sib);\n");
        sb.append("          if (st && st.indexOf(req.fingerprint) < 0) parts.push(st);\n");
        sb.append("        }\n");
        sb.append("        sib = sib.nextElementSibling;\n");
        sb.append("      }\n");
        sb.append("      var joined = norm(parts.join('\\n'));\n");
        sb.append("      if (joined.length >= 2) return joined;\n");
        sb.append("      cur = cur.parentElement;\n");
        sb.append("    }\n");
        sb.append("    return '';\n");
        sb.append("  }\n\n");

        sb.append("  function extractCandidateReply(req) {\n");
        sb.append("    var logItems = collectMuseLogItems();\n");
        sb.append("    if (logItems.length > 0 || document.querySelector('[role=\"log\"]')) {\n");
        sb.append("      // 严格锚定在本次新发送的用户气泡之后，彻底杜绝冷启动历史加载串回旧回复\n");
        sb.append("      var anchorIdx = -1;\n");
        sb.append("      for (var u = logItems.length - 1; u >= 0; u--) {\n");
        sb.append("        var it = logItems[u];\n");
        sb.append("        if (it.role === 'user' && (!req.baseUserIds || !req.baseUserIds[it.id]) && compact(it.text).indexOf(req.fingerprint) >= 0) {\n");
        sb.append("          anchorIdx = u;\n");
        sb.append("          break;\n");
        sb.append("        }\n");
        sb.append("      }\n");
        sb.append("      if (anchorIdx < 0) return '';\n");
        sb.append("      var newParts = [];\n");
        sb.append("      var anyActions = false;\n");
        sb.append("      for (var m = anchorIdx + 1; m < logItems.length; m++) {\n");
        sb.append("        var item = logItems[m];\n");
        sb.append("        if (item.role === 'user') break;\n");
        sb.append("        if (item.role === 'assistant' && (!req.baseMuseIds || !req.baseMuseIds[item.id]) && item.text && item.text.indexOf(req.fingerprint) < 0) {\n");
        sb.append("          newParts.push(item.text);\n");
        sb.append("          if (item.hasActions) anyActions = true;\n");
        sb.append("        }\n");
        sb.append("      }\n");
        sb.append("      req.museActionsReady = anyActions;\n");
        sb.append("      return norm(newParts.join('\\n'));\n");
        sb.append("    }\n");
        sb.append("    var composer = findComposer();\n");
        sb.append("    var structured = collectStructuredAssistantTexts(composer);\n");
        sb.append("    if (structured.length > req.baseStructuredCount) {\n");
        sb.append("      var newest = structured[structured.length - 1];\n");
        sb.append("      if (newest && newest.indexOf(req.fingerprint) < 0) return newest;\n");
        sb.append("    } else if (structured.length > 0 && structured.length === req.baseStructuredCount) {\n");
        sb.append("      var last = structured[structured.length - 1];\n");
        sb.append("      if (last && last !== req.baseStructuredLast && last.indexOf(req.fingerprint) < 0) return last;\n");
        sb.append("    }\n");
        sb.append("    var afterUser = extractReplyAfterUserPrompt(req, composer);\n");
        sb.append("    if (afterUser) return afterUser;\n");
        sb.append("    var generic = collectGenericBlocks(composer);\n");
        sb.append("    for (var i = generic.length - 1; i >= req.baseGenericCount; i--) {\n");
        sb.append("      var t = generic[i].text;\n");
        sb.append("      if (!t || (req.fingerprint && compact(t).indexOf(req.fingerprint) >= 0)) continue;\n");
        sb.append("      if (t !== req.baseGenericLast) return t;\n");
        sb.append("    }\n");
        sb.append("    return '';\n");
        sb.append("  }\n\n");

        sb.append("  function cancelActive() {\n");
        sb.append("    if (!activeReq) return;\n");
        sb.append("    if (activeReq.timer) clearInterval(activeReq.timer);\n");
        sb.append("    if (activeReq.retryTimer) clearTimeout(activeReq.retryTimer);\n");
        sb.append("    if (activeReq.checkTimer) clearTimeout(activeReq.checkTimer);\n");
        sb.append("    if (activeReq.observer) { try { activeReq.observer.disconnect(); } catch (e) {} }\n");
        sb.append("    activeReq = null;\n");
        sb.append("  }\n\n");

        sb.append("  function diagnose() {\n");
        sb.append("    var c = findComposer();\n");
        sb.append("    var sbBtn = c ? findSendButton(c) : null;\n");
        sb.append("    var st = collectStructuredAssistantTexts(c);\n");
        sb.append("    var gb = collectGenericBlocks(c);\n");
        sb.append("    return JSON.stringify({\n");
        sb.append("      url: window.location ? window.location.href : '',\n");
        sb.append("      title: document.title || '',\n");
        sb.append("      hasComposer: !!c,\n");
        sb.append("      composerTag: c ? (c.tagName + (c.isContentEditable ? '[CE]' : '')) : '',\n");
        sb.append("      hasSendBtn: !!sbBtn,\n");
        sb.append("      structuredCount: st.length,\n");
        sb.append("      genericCount: gb.length,\n");
        sb.append("      stopVisible: hasStopButton(),\n");
        sb.append("      inFlightStreams: inFlightStreams,\n");
        sb.append("      loginWall: isLikelyLoginWall()\n");
        sb.append("    });\n");
        sb.append("  }\n\n");

        sb.append("  function startNewChat() {\n");
        sb.append("    cancelActive();\n");
        sb.append("    var links = document.querySelectorAll('a, button, [role=\"button\"]');\n");
        sb.append("    for (var i = 0; i < links.length; i++) {\n");
        sb.append("      var el = links[i];\n");
        sb.append("      if (!isVisible(el)) continue;\n");
        sb.append("      var sig = [el.getAttribute('aria-label'), el.getAttribute('title'), compact(el.textContent), el.getAttribute('data-testid')].join(' ');\n");
        sb.append("      if (RE_NEW_CHAT.test(sig)) {\n");
        sb.append("        try { el.click(); return 'clicked'; } catch (e) {}\n");
        sb.append("      }\n");
        sb.append("    }\n");
        sb.append("    if (window.location && window.location.pathname && window.location.pathname !== '/') {\n");
        sb.append("      window.location.href = 'https://muse.ai/';\n");
        sb.append("      return 'navigated';\n");
        sb.append("    }\n");
        sb.append("    return 'stay';\n");
        sb.append("  }\n\n");

        sb.append("  function sendPrompt(requestId, promptText, stopMarker) {\n");
        sb.append("    cancelActive();\n");
        sb.append("    wrapNetworkOnce();\n");
        sb.append("    var cleanPrompt = String(promptText || '').trim();\n");
        sb.append("    if (!cleanPrompt) {\n");
        sb.append("      emit({ type: 'error', requestId: requestId, code: 'EMPTY_PROMPT', message: 'Prompt is empty' });\n");
        sb.append("      return;\n");
        sb.append("    }\n");
        sb.append("    var sentCompact = compact(cleanPrompt);\n");
        sb.append("    var fpLen = Math.min(34, sentCompact.length);\n");
        sb.append("    var fp = sentCompact.slice(Math.max(0, sentCompact.length - fpLen));\n");
        sb.append("    var req = {\n");
        sb.append("      id: requestId,\n");
        sb.append("      prompt: cleanPrompt,\n");
        sb.append("      stopMarker: String(stopMarker || ''),\n");
        sb.append("      sentCompact: sentCompact,\n");
        sb.append("      fingerprint: fp,\n");
        sb.append("      startedAt: Date.now(),\n");
        sb.append("      sentAt: 0,\n");
        sb.append("      lastText: '',\n");
        sb.append("      lastTextChangedAt: 0,\n");
        sb.append("      lastEmitAt: 0,\n");
        sb.append("      retriedEnter: false,\n");
        sb.append("      museActionsReady: false,\n");
        sb.append("      baseStructuredCount: 0,\n");
        sb.append("      baseStructuredLast: '',\n");
        sb.append("      baseMuseIds: Object.create(null),\n");
        sb.append("      baseUserIds: Object.create(null),\n");
        sb.append("      baseGenericCount: 0,\n");
        sb.append("      baseGenericLast: '',\n");
        sb.append("      timer: null,\n");
        sb.append("      retryTimer: null,\n");
        sb.append("      checkTimer: null,\n");
        sb.append("      observer: null\n");
        sb.append("    };\n");
        sb.append("    activeReq = req;\n");
        sb.append("    sawStreamDuringReq = false;\n");
        sb.append("    var waitAttempts = 0;\n\n");

        sb.append("    function finishNow(finalText, truncated) {\n");
        sb.append("      if (activeReq !== req) return;\n");
        sb.append("      var dur = Date.now() - req.startedAt;\n");
        sb.append("      cancelActive();\n");
        sb.append("      emit({ type: 'done', requestId: req.id, text: finalText, durationMs: dur, truncated: !!truncated });\n");
        sb.append("    }\n\n");

        sb.append("    function checkProgress() {\n");
        sb.append("      if (activeReq !== req) return;\n");
        sb.append("      var now = Date.now();\n");
        sb.append("      if (inFlightStreams > 0 && (now - lastStreamAt) > 25000) inFlightStreams = 0;\n");
        sb.append("      if (!req.retriedEnter && (now - req.sentAt) > 600 && !req.lastText) {\n");
        sb.append("        var cNow = findComposer();\n");
        sb.append("        if (cNow && compact(readComposer(cNow)).indexOf(req.fingerprint) >= 0) {\n");
        sb.append("          req.retriedEnter = true;\n");
        sb.append("          var bNow = findSendButton(cNow);\n");
        sb.append("          if (bNow) { try { bNow.click(); } catch (e) {} } else { dispatchEnter(cNow); }\n");
        sb.append("        }\n");
        sb.append("      }\n");
        sb.append("      var candidate = extractCandidateReply(req);\n");
        sb.append("      if (candidate && candidate !== req.lastText) {\n");
        sb.append("        req.lastText = candidate;\n");
        sb.append("        req.lastTextChangedAt = now;\n");
        sb.append("        if (now - req.lastEmitAt >= 120) {\n");
        sb.append("          req.lastEmitAt = now;\n");
        sb.append("          emit({ type: 'delta', requestId: req.id, text: candidate });\n");
        sb.append("        }\n");
        sb.append("      }\n");
        sb.append("      // 1) 命中插件指定的确定性结束符（如 >>>）：零多余等待，立即收尾！\n");
        sb.append("      if (req.stopMarker && req.lastText && req.lastText.indexOf(req.stopMarker) >= 0) {\n");
        sb.append("        finishNow(req.lastText, false);\n");
        sb.append("        return;\n");
        sb.append("      }\n");
        sb.append("      var stopVis = hasStopButton();\n");
        sb.append("      var elapsed = now - req.sentAt;\n");
        sb.append("      var quietMs = req.lastTextChangedAt > 0 ? (now - req.lastTextChangedAt) : 0;\n");
        sb.append("      // 2) 若 Muse 气泡已渲染完成态操作栏（留下心情/更多选项），大幅缩短静止等待\n");
        sb.append("      var stableNeed = req.museActionsReady ? (req.stopMarker ? 950 : 450) : (sawStreamDuringReq ? 1000 : 1800);\n");
        sb.append("      if (req.lastText && req.lastText.length >= 2 && !stopVis && inFlightStreams === 0 && quietMs >= stableNeed && elapsed >= 900) {\n");
        sb.append("        finishNow(req.lastText, false);\n");
        sb.append("        return;\n");
        sb.append("      }\n");
        sb.append("      if (elapsed > 65000) {\n");
        sb.append("        var partial = req.lastText;\n");
        sb.append("        if (partial && partial.length >= 2) {\n");
        sb.append("          finishNow(partial, true);\n");
        sb.append("        } else {\n");
        sb.append("          cancelActive();\n");
        sb.append("          emit({ type: 'error', requestId: req.id, code: 'TIMEOUT', message: 'Muse response timed out', debug: diagnose() });\n");
        sb.append("        }\n");
        sb.append("      }\n");
        sb.append("    }\n\n");

        sb.append("    function beginWatching() {\n");
        sb.append("      if (activeReq !== req) return;\n");
        sb.append("      var root = document.querySelector('[role=\"log\"]') || document.querySelector('main') || document.body;\n");
        sb.append("      if (root && typeof MutationObserver === 'function') {\n");
        sb.append("        try {\n");
        sb.append("          req.observer = new MutationObserver(function() {\n");
        sb.append("            if (activeReq !== req || req.checkTimer) return;\n");
        sb.append("            req.checkTimer = setTimeout(function() {\n");
        sb.append("              req.checkTimer = null;\n");
        sb.append("              checkProgress();\n");
        sb.append("            }, 35);\n");
        sb.append("          });\n");
        sb.append("          req.observer.observe(root, { childList: true, characterData: true, subtree: true });\n");
        sb.append("        } catch (e) {}\n");
        sb.append("      }\n");
        sb.append("      req.timer = setInterval(checkProgress, 220);\n");
        sb.append("    }\n\n");

        sb.append("    function trySubmit() {\n");
        sb.append("      if (activeReq !== req) return;\n");
        sb.append("      var composer = findComposer();\n");
        sb.append("      if (!composer) {\n");
        sb.append("        if (isLikelyLoginWall()) {\n");
        sb.append("          cancelActive();\n");
        sb.append("          emit({ type: 'error', requestId: req.id, code: 'NOT_LOGGED_IN', message: 'Please sign in to Muse account first', debug: diagnose() });\n");
        sb.append("          return;\n");
        sb.append("        }\n");
        sb.append("        waitAttempts++;\n");
        sb.append("        if (waitAttempts < 24) {\n");
        sb.append("          req.retryTimer = setTimeout(trySubmit, 250);\n");
        sb.append("          return;\n");
        sb.append("        }\n");
        sb.append("        cancelActive();\n");
        sb.append("        emit({ type: 'error', requestId: req.id, code: 'COMPOSER_NOT_FOUND', message: 'Muse input box not found', debug: diagnose() });\n");
        sb.append("        return;\n");
        sb.append("      }\n");
        sb.append("      var baseLog = collectMuseLogItems();\n");
        sb.append("      req.baseMuseIds = Object.create(null);\n");
        sb.append("      req.baseUserIds = Object.create(null);\n");
        sb.append("      for (var bi = 0; bi < baseLog.length; bi++) {\n");
        sb.append("        if (baseLog[bi].role === 'user') req.baseUserIds[baseLog[bi].id] = true;\n");
        sb.append("        else if (baseLog[bi].role === 'assistant') req.baseMuseIds[baseLog[bi].id] = true;\n");
        sb.append("      }\n");
        sb.append("      var baseSt = collectStructuredAssistantTexts(composer);\n");
        sb.append("      var baseGb = collectGenericBlocks(composer);\n");
        sb.append("      req.baseStructuredCount = baseSt.length;\n");
        sb.append("      req.baseStructuredLast = baseSt.length ? baseSt[baseSt.length - 1] : '';\n");
        sb.append("      req.baseGenericCount = baseGb.length;\n");
        sb.append("      req.baseGenericLast = baseGb.length ? baseGb[baseGb.length - 1].text : '';\n");
        sb.append("      setComposerText(composer, req.prompt);\n");
        sb.append("      var btnTries = 0;\n");
        sb.append("      function clickWhenReady() {\n");
        sb.append("        if (activeReq !== req) return;\n");
        sb.append("        var sendBtn = findSendButton(composer);\n");
        sb.append("        if (sendBtn) {\n");
        sb.append("          req.sentAt = Date.now();\n");
        sb.append("          try { sendBtn.click(); } catch (e) { dispatchEnter(composer); }\n");
        sb.append("          emit({ type: 'sent', requestId: req.id });\n");
        sb.append("          beginWatching();\n");
        sb.append("          return;\n");
        sb.append("        }\n");
        sb.append("        btnTries++;\n");
        sb.append("        if (btnTries < 8) {\n");
        sb.append("          req.retryTimer = setTimeout(clickWhenReady, 25);\n");
        sb.append("        } else {\n");
        sb.append("          req.sentAt = Date.now();\n");
        sb.append("          dispatchEnter(composer);\n");
        sb.append("          emit({ type: 'sent', requestId: req.id });\n");
        sb.append("          beginWatching();\n");
        sb.append("        }\n");
        sb.append("      }\n");
        sb.append("      req.retryTimer = setTimeout(clickWhenReady, 25);\n");
        sb.append("    }\n");
        sb.append("    trySubmit();\n");
        sb.append("  }\n\n");

        sb.append("  window.__museFuelBridge = {\n");
        sb.append("    version: VERSION,\n");
        sb.append("    sendPrompt: sendPrompt,\n");
        sb.append("    startNewChat: startNewChat,\n");
        sb.append("    cancel: cancelActive,\n");
        sb.append("    stop: cancelActive,\n");
        sb.append("    diagnose: diagnose\n");
        sb.append("  };\n");
        sb.append("})();\n");
        return sb.toString();
    }

    public static String buildFuelStopScript() {
        return ";(function(){try{if(window.__museFuelBridge)window.__museFuelBridge.stop();}catch(e){}})();";
    }

    public static String buildFuelSendCall(String requestId, String promptText) {
        return buildFuelSendCall(requestId, promptText, "");
    }

    public static String buildFuelSendCall(String requestId, String promptText, String stopMarker) {
        return ";(function(){try{if(window.__museFuelBridge)window.__museFuelBridge.sendPrompt("
                + JSONObject.quote(requestId) + "," + JSONObject.quote(promptText)
                + "," + JSONObject.quote(stopMarker == null ? "" : stopMarker)
                + ");}catch(e){if(window.MuseFuelNative)window.MuseFuelNative.onFuelEvent("
                + "JSON.stringify({type:'error',requestId:" + JSONObject.quote(requestId)
                + ",code:'JS_ERR',message:String(e)}));}})();";
    }

    public static String buildFuelNewChatCall() {
        return ";(function(){try{return window.__museFuelBridge?window.__museFuelBridge.startNewChat():'missing';}catch(e){return 'err:'+e;}})();";
    }

    /**
     * 构造注入到沙箱插件 WebView 的 window.MusePluginHost API 垫片（通过 DOCUMENT_START_SCRIPT 注入）。
     * 跨平台协议版本 bridgeVersion = 1，未来 Windows WebView2 可暴露完全一致的 API。
     */
    public static String buildPluginHostShimScript(String initialContextJson) {
        String safeCtx = (initialContextJson == null || initialContextJson.trim().isEmpty())
                ? "{}" : initialContextJson.trim();
        StringBuilder sb = new StringBuilder(6000);
        sb.append("(function(){\n");
        sb.append("  'use strict';\n");
        sb.append("  if (window.MusePluginHost && window.MusePluginHost.__version === '").append(HOST_SHIM_VERSION).append("') return;\n");
        sb.append("  var ctx = ").append(safeCtx).append(";\n");
        sb.append("  var pending = Object.create(null);\n");
        sb.append("  var listeners = Object.create(null);\n");
        sb.append("  var seq = 1;\n");
        sb.append("  var ttsCallbacks = Object.create(null);\n");
        sb.append("  var sttCallback = null;\n\n");

        sb.append("  function nativeBridge() { return window.__MuseHostNative || null; }\n");
        sb.append("  function emitEvent(name, detail) {\n");
        sb.append("    var list = listeners[name];\n");
        sb.append("    if (list) {\n");
        sb.append("      for (var i = 0; i < list.length; i++) {\n");
        sb.append("        try { list[i](detail); } catch (e) {}\n");
        sb.append("      }\n");
        sb.append("    }\n");
        sb.append("  }\n\n");

        sb.append("  window.__MuseHostReceive = function(rawJson) {\n");
        sb.append("    var msg;\n");
        sb.append("    try { msg = typeof rawJson === 'string' ? JSON.parse(rawJson) : rawJson; } catch (e) { return; }\n");
        sb.append("    if (!msg || !msg.event) return;\n");
        sb.append("    var ev = msg.event;\n");
        sb.append("    if (ev === 'contextChanged' && msg.context) {\n");
        sb.append("      ctx = msg.context;\n");
        sb.append("      emitEvent('contextChanged', ctx);\n");
        sb.append("      return;\n");
        sb.append("    }\n");
        sb.append("    if (ev === 'fuelDelta') {\n");
        sb.append("      var p = pending[msg.requestId];\n");
        sb.append("      if (p && typeof p.onChunk === 'function') { try { p.onChunk(msg.text || ''); } catch (e) {} }\n");
        sb.append("      emitEvent('fuelDelta', msg);\n");
        sb.append("      return;\n");
        sb.append("    }\n");
        sb.append("    if (ev === 'fuelDone') {\n");
        sb.append("      var p2 = pending[msg.requestId];\n");
        sb.append("      if (p2) {\n");
        sb.append("        delete pending[msg.requestId];\n");
        sb.append("        p2.resolve({ text: msg.text || '', fuelMode: msg.fuelMode || 'live', durationMs: msg.durationMs || 0, truncated: !!msg.truncated });\n");
        sb.append("      }\n");
        sb.append("      emitEvent('fuelDone', msg);\n");
        sb.append("      return;\n");
        sb.append("    }\n");
        sb.append("    if (ev === 'fuelError') {\n");
        sb.append("      var p3 = pending[msg.requestId];\n");
        sb.append("      if (p3) {\n");
        sb.append("        delete pending[msg.requestId];\n");
        sb.append("        var err = new Error(msg.message || msg.code || 'Muse fuel error');\n");
        sb.append("        err.code = msg.code || 'FUEL_ERROR';\n");
        sb.append("        p3.reject(err);\n");
        sb.append("      }\n");
        sb.append("      emitEvent('fuelError', msg);\n");
        sb.append("      return;\n");
        sb.append("    }\n");
        sb.append("    if (ev === 'ttsStart' || ev === 'ttsEnd' || ev === 'ttsError') {\n");
        sb.append("      var tc = ttsCallbacks[msg.utteranceId];\n");
        sb.append("      if (tc) {\n");
        sb.append("        if (ev === 'ttsStart' && tc.onStart) try { tc.onStart(msg); } catch (e) {}\n");
        sb.append("        if (ev === 'ttsEnd') { delete ttsCallbacks[msg.utteranceId]; if (tc.onEnd) try { tc.onEnd(msg); } catch (e) {} }\n");
        sb.append("        if (ev === 'ttsError') { delete ttsCallbacks[msg.utteranceId]; if (tc.onError) try { tc.onError(msg); } catch (e) {} }\n");
        sb.append("      }\n");
        sb.append("      emitEvent(ev, msg);\n");
        sb.append("      return;\n");
        sb.append("    }\n");
        sb.append("    if (ev === 'sttPartial' || ev === 'sttResult' || ev === 'sttError' || ev === 'sttEnd') {\n");
        sb.append("      if (sttCallback) {\n");
        sb.append("        if (ev === 'sttPartial' && sttCallback.onPartial) try { sttCallback.onPartial(msg.text || ''); } catch (e) {}\n");
        sb.append("        if (ev === 'sttResult' && sttCallback.onResult) try { sttCallback.onResult(msg.text || ''); } catch (e) {}\n");
        sb.append("        if (ev === 'sttError' && sttCallback.onError) try { sttCallback.onError(msg.code || 'STT_ERROR', msg.message || ''); } catch (e) {}\n");
        sb.append("        if (ev === 'sttEnd') { var sc = sttCallback; sttCallback = null; if (sc.onEnd) try { sc.onEnd(); } catch (e) {} }\n");
        sb.append("      }\n");
        sb.append("      emitEvent(ev, msg);\n");
        sb.append("      return;\n");
        sb.append("    }\n");
        sb.append("    emitEvent(ev, msg);\n");
        sb.append("  };\n\n");

        sb.append("  var host = {\n");
        sb.append("    __version: '").append(HOST_SHIM_VERSION).append("',\n");
        sb.append("    bridgeVersion: 1,\n");
        sb.append("    platform: 'android',\n");
        sb.append("    getContext: function() {\n");
        sb.append("      var nb = nativeBridge();\n");
        sb.append("      if (nb && typeof nb.getContextJson === 'function') {\n");
        sb.append("        try { ctx = JSON.parse(nb.getContextJson()); } catch (e) {}\n");
        sb.append("      }\n");
        sb.append("      return ctx;\n");
        sb.append("    },\n");
        sb.append("    startSession: function(opts) {\n");
        sb.append("      opts = opts || {};\n");
        sb.append("      var nb = nativeBridge();\n");
        sb.append("      if (nb && typeof nb.startSession === 'function') {\n");
        sb.append("        try {\n");
        sb.append("          var res = JSON.parse(nb.startSession(JSON.stringify(opts)));\n");
        sb.append("          return Promise.resolve(res);\n");
        sb.append("        } catch (e) { return Promise.reject(e); }\n");
        sb.append("      }\n");
        sb.append("      return Promise.resolve({ ok: true, fuelMode: 'demo' });\n");
        sb.append("    },\n");
        sb.append("    sendTurn: function(prompt, opts) {\n");
        sb.append("      opts = opts || {};\n");
        sb.append("      var nb = nativeBridge();\n");
        sb.append("      if (!nb || typeof nb.sendTurn !== 'function') {\n");
        sb.append("        return Promise.reject(new Error('Native host bridge unavailable'));\n");
        sb.append("      }\n");
        sb.append("      var reqId = 'req_' + (seq++) + '_' + Date.now();\n");
        sb.append("      return new Promise(function(resolve, reject) {\n");
        sb.append("        pending[reqId] = { resolve: resolve, reject: reject, onChunk: opts.onChunk || null };\n");
        sb.append("        try {\n");
        sb.append("          if (typeof nb.sendTurnWithMarker === 'function') {\n");
        sb.append("            nb.sendTurnWithMarker(reqId, String(prompt || ''), !!opts.newChat, String(opts.stopMarker || ''));\n");
        sb.append("          } else {\n");
        sb.append("            nb.sendTurn(reqId, String(prompt || ''), !!opts.newChat);\n");
        sb.append("          }\n");
        sb.append("        } catch (e) {\n");
        sb.append("          delete pending[reqId];\n");
        sb.append("          reject(e);\n");
        sb.append("        }\n");
        sb.append("      });\n");
        sb.append("    },\n");
        sb.append("    cancelTurn: function() {\n");
        sb.append("      var nb = nativeBridge();\n");
        sb.append("      if (nb && typeof nb.cancelTurn === 'function') nb.cancelTurn();\n");
        sb.append("      Object.keys(pending).forEach(function(k){\n");
        sb.append("        var p = pending[k]; delete pending[k];\n");
        sb.append("        var err = new Error('Cancelled'); err.code = 'CANCELLED'; p.reject(err);\n");
        sb.append("      });\n");
        sb.append("    },\n");
        sb.append("    peekMuseChat: function() { var nb = nativeBridge(); if (nb && nb.peekMuseChat) nb.peekMuseChat(); },\n");
        sb.append("    openFuelPicker: function() { var nb = nativeBridge(); if (nb && nb.openFuelPicker) nb.openFuelPicker(); },\n");
        sb.append("    close: function() { var nb = nativeBridge(); if (nb && nb.closePlugin) nb.closePlugin(); },\n");
        sb.append("    storage: {\n");
        sb.append("      get: function(key) { var nb = nativeBridge(); return nb && nb.storageGet ? nb.storageGet(String(key)) : null; },\n");
        sb.append("      set: function(key, val) { var nb = nativeBridge(); return !!(nb && nb.storageSet && nb.storageSet(String(key), val == null ? null : String(val))); },\n");
        sb.append("      remove: function(key) { var nb = nativeBridge(); return !!(nb && nb.storageRemove && nb.storageRemove(String(key))); },\n");
        sb.append("      clear: function() { var nb = nativeBridge(); return !!(nb && nb.storageClear && nb.storageClear()); }\n");
        sb.append("    },\n");
        sb.append("    tts: {\n");
        sb.append("      isAvailable: function() { var nb = nativeBridge(); return !!(nb && nb.ttsIsAvailable && nb.ttsIsAvailable()); },\n");
        sb.append("      listVoices: function() {\n");
        sb.append("        var nb = nativeBridge();\n");
        sb.append("        if (!nb || !nb.ttsListVoicesJson) return [];\n");
        sb.append("        try { return JSON.parse(nb.ttsListVoicesJson()) || []; } catch (e) { return []; }\n");
        sb.append("      },\n");
        sb.append("      speak: function(text, opts) {\n");
        sb.append("        opts = opts || {};\n");
        sb.append("        var nb = nativeBridge();\n");
        sb.append("        if (!nb || !nb.ttsSpeak) return false;\n");
        sb.append("        var uid = 'utt_' + (seq++) + '_' + Date.now();\n");
        sb.append("        ttsCallbacks[uid] = { onStart: opts.onStart, onEnd: opts.onEnd, onError: opts.onError };\n");
        sb.append("        var ok = nb.ttsSpeak(uid, String(text || ''), JSON.stringify({\n");
        sb.append("          voiceName: opts.voiceName || '',\n");
        sb.append("          pitch: typeof opts.pitch === 'number' ? opts.pitch : 1.0,\n");
        sb.append("          rate: typeof opts.rate === 'number' ? opts.rate : 1.0,\n");
        sb.append("          mimicGlitch: !!opts.mimicGlitch,\n");
        sb.append("          gender: opts.gender || ''\n");
        sb.append("        }));\n");
        sb.append("        if (!ok) delete ttsCallbacks[uid];\n");
        sb.append("        return !!ok;\n");
        sb.append("      },\n");
        sb.append("      stop: function() {\n");
        sb.append("        ttsCallbacks = Object.create(null);\n");
        sb.append("        var nb = nativeBridge();\n");
        sb.append("        if (nb && nb.ttsStop) nb.ttsStop();\n");
        sb.append("      }\n");
        sb.append("    },\n");
        sb.append("    stt: {\n");
        sb.append("      isAvailable: function() { var nb = nativeBridge(); return !!(nb && nb.sttIsAvailable && nb.sttIsAvailable()); },\n");
        sb.append("      start: function(opts) {\n");
        sb.append("        opts = opts || {};\n");
        sb.append("        var nb = nativeBridge();\n");
        sb.append("        if (!nb || !nb.sttStart) return false;\n");
        sb.append("        sttCallback = { onPartial: opts.onPartial, onResult: opts.onResult, onError: opts.onError, onEnd: opts.onEnd };\n");
        sb.append("        return !!nb.sttStart(String(opts.lang || 'zh-CN'));\n");
        sb.append("      },\n");
        sb.append("      stop: function() {\n");
        sb.append("        var nb = nativeBridge();\n");
        sb.append("        if (nb && nb.sttStop) nb.sttStop();\n");
        sb.append("      }\n");
        sb.append("    },\n");
        sb.append("    on: function(ev, fn) {\n");
        sb.append("      if (!ev || typeof fn !== 'function') return;\n");
        sb.append("      if (!listeners[ev]) listeners[ev] = [];\n");
        sb.append("      listeners[ev].push(fn);\n");
        sb.append("    },\n");
        sb.append("    off: function(ev, fn) {\n");
        sb.append("      var list = listeners[ev]; if (!list) return;\n");
        sb.append("      listeners[ev] = list.filter(function(x){ return x !== fn; });\n");
        sb.append("    }\n");
        sb.append("  };\n");
        sb.append("  window.MusePluginHost = host;\n");
        sb.append("  try { window.dispatchEvent(new CustomEvent('muse-plugin-host-ready', { detail: ctx })); } catch (e) {}\n");
        sb.append("})();\n");
        return sb.toString();
    }

    /** 构造 Android -> 插件 WebView 的安全回调脚本。 */
    public static String buildDispatchToPluginScript(String eventJson) {
        return ";(function(){try{if(window.__MuseHostReceive)window.__MuseHostReceive("
                + JSONObject.quote(eventJson) + ");}catch(e){}})();";
    }

    /**
     * 清理 Muse 回复中可能混入的尾部机器状态标签（如 <<<NW{...}>>>），便于日志展示或测试校验。
     */
    public static String stripStateMarker(String reply) {
        if (reply == null) return "";
        int idx = reply.lastIndexOf("<<<NW");
        if (idx >= 0) {
            return reply.substring(0, idx).trim();
        }
        return reply.trim();
    }
}
