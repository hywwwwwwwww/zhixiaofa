/**
 * @file common.js —— 职小法前端公共库
 * @description 基于 jQuery 封装统一 AJAX、登录态、提示、分页与格式化工具。
 *              所有页面只依赖本文件暴露的 window.ZF 命名空间，避免各页面重复造轮子。
 * @author 职小法小组
 * @version 1.0
 */

/* global jQuery */
(function (window, $) {
  'use strict';

  /** 应用上下文路径（部署在 /zhixiaofa 下） */
  var CTX = (function () {
    var path = window.location.pathname;
    var idx = path.indexOf('/pages/');
    if (idx > 0) {
      return path.substring(0, idx);
    }
    idx = path.indexOf('/admin/');
    if (idx > 0) {
      return path.substring(0, idx);
    }
    return path.replace(/\/[^/]*$/, '');
  })();

  /** 后端接口根地址 */
  var API_BASE = CTX + '/api';

  /** 统一响应成功码 */
  var CODE_SUCCESS = 10000;
  /** 未登录错误码 */
  var CODE_UNAUTHORIZED = 11301;

  var ZF = {};

  ZF.CTX = CTX;
  ZF.API_BASE = API_BASE;

  /* ==================================================================
   *  AJAX 封装
   * ================================================================== */

  /**
   * 发送 AJAX 请求。
   *
   * 约定：后端所有接口都返回 { code, message, data }，
   * code === 10000 视为成功，其余情况自动弹出错误提示。
   *
   * @param {string} url    相对 API_BASE 的路径，如 '/qa'
   * @param {string} method HTTP 方法
   * @param {Object} [data] 请求体（自动 JSON 序列化）
   * @param {Object} [opts] 可选项 { silent: 不弹错误提示, loading: 显示加载遮罩 }
   * @returns {Promise<Object>} resolve(后端 data 字段)，失败直接 reject，业务层只需处理成功分支
   */
  ZF.request = function (url, method, data, opts) {
    opts = opts || {};
    // 记录发起请求时的页面代号：站内无刷新切换后，旧页面迟到的响应一律丢弃
    var pageGen = ZF._pageGen || 0;
    return new Promise(function (resolve, reject) {
      var settings = {
        url: API_BASE + url,
        type: method || 'GET',
        dataType: 'json',
        xhrFields: { withCredentials: true }
      };
      if (data !== undefined && data !== null && method !== 'GET') {
        settings.contentType = 'application/json;charset=UTF-8';
        settings.data = JSON.stringify(data);
      } else if (data && method === 'GET') {
        settings.data = data;
      }
      if (opts.loading !== false) {
        $('body').css('cursor', 'progress');
      }
      settings.complete = function () {
        $('body').css('cursor', '');
      };
      settings.success = function (res) {
        if (pageGen !== (ZF._pageGen || 0)) {
          reject({ code: -2, message: 'stale' });
          return;
        }
        if (res && res.code === CODE_SUCCESS) {
          resolve(res.data);
          return;
        }
        var msg = (res && res.message) || '请求失败';
        if (res && res.code === CODE_UNAUTHORIZED) {
          ZF.toast('登录已失效，请重新登录', 'warn');
          setTimeout(function () { ZF.redirectLogin(); }, 900);
          reject(res);
          return;
        }
        if (!opts.silent) {
          ZF.toast(msg, 'error');
        }
        reject(res || { code: -1, message: msg });
      };
      settings.error = function (xhr) {
        if (pageGen !== (ZF._pageGen || 0)) {
          reject({ code: -2, message: 'stale' });
          return;
        }
        var msg = '网络异常，请稍后重试';
        var unauthorized = !!(xhr && (xhr.status === 401
          || (xhr.responseJSON && xhr.responseJSON.code === CODE_UNAUTHORIZED)));
        if (xhr && xhr.responseJSON && xhr.responseJSON.message) {
          msg = xhr.responseJSON.message;
        } else if (xhr && xhr.status === 401) {
          msg = '请先登录';
        }
        if (!opts.silent) {
          ZF.toast(msg, 'error');
        }
        // 任何 401（带 JSON 响应体也一样）都跳登录页 —— 之前这里有 responseJSON 时不跳，
        // 会话过期后点「退出」等操作就表现为「点了没反应」
        if (unauthorized) {
          setTimeout(function () { ZF.redirectLogin(); }, 900);
        }
        reject({ code: xhr && xhr.status, message: msg });
      };
      $.ajax(settings);
    });
  };

  /** GET 请求 */
  ZF.get = function (url, params, opts) {
    return ZF.request(url, 'GET', params, opts);
  };
  /** POST 请求 */
  ZF.post = function (url, data, opts) {
    return ZF.request(url, 'POST', data, opts);
  };
  /** PUT 请求 */
  ZF.put = function (url, data, opts) {
    return ZF.request(url, 'PUT', data, opts);
  };
  /** DELETE 请求 */
  ZF.del = function (url, params, opts) {
    return ZF.request(url, 'DELETE', params, opts);
  };

  /* ==================================================================
   *  登录态
   * ================================================================== */

  /** 缓存当前登录用户，避免每个页面重复请求 */
  var currentUser = null;

  /**
   * 获取当前登录用户（带缓存）。
   * @returns {Promise<Object|null>} 未登录时 resolve(null)
   */
  ZF.currentUser = function () {
    if (currentUser) {
      return Promise.resolve(currentUser);
    }
    return ZF.get('/auth/me', null, { silent: true }).then(function (user) {
      currentUser = user;
      return user;
    }).catch(function () {
      return null;
    });
  };

  /** 清空用户缓存（资料修改后调用） */
  ZF.clearUserCache = function () {
    currentUser = null;
  };

  /**
   * 页面级登录校验：未登录跳转到登录页。
   * @param {boolean} [needAdmin] 是否要求管理员身份
   * @returns {Promise<Object>} 登录用户
   */
  ZF.requireLogin = function (needAdmin) {
    return ZF.currentUser().then(function (user) {
      if (!user) {
        ZF.setRedirect();
        window.location.href = CTX + '/login.html';
        return Promise.reject('unauthenticated');
      }
      if (needAdmin && user.role !== 'ADMIN') {
        ZF.toast('该页面仅管理员可访问', 'error');
        setTimeout(function () { window.location.href = CTX + '/pages/home.html'; }, 1000);
        return Promise.reject('forbidden');
      }
      return user;
    });
  };

  /**
   * 退出登录。
   *
   * **默认就会弹二次确认**（`ZF.logout()` 不传参数也确认）。
   *
   * <h4>为什么把「确认」做成默认</h4>
   * <p>「退出登录」是一次不可撤销的动作，任何入口都该先问一句。
   * 早先的写法是「传了文案才确认」，于是**调用点漏传就等于直接退出** ——
   * 实测就踩过：管理端顶栏的「退出」按钮漏传文案，点一下立刻退出、没有挽回余地
   * （同一份文件里另一个「换账号登录」按钮传了，所以看起来像是有的）。
   * 这类「默认不安全、要靠每个调用点自觉」的 API 一定会再漏，改成默认安全。</p>
   *
   * @param {string|boolean} [confirmText] 自定义确认文案；
   *        显式传 `''` 或 `false` 表示**不确认、直接退出**（留给程序化登出场景）。
   * @returns {Promise} 确认链或登出请求
   */
  ZF.logout = function (confirmText) {
    function doLogout() {
      // 退出成功 → 清本地状态回登录页；
      // 失败时让 ZF.request 统一 toast（网络异常 / 登录已失效）—— 401 还会自动跳登录页，
      // 不会再出现「点了没反应」。只有会话真的失效时才需要回登录页；网络异常时服务端会话仍在，
      // 强行跳 login.html 会被「已登录自动进首页」再弹回来，反而像退出失败。
      function finish() {
        ZF.clearUserCache();
        // 退出即结束这次会话：清掉可能残留的来源记录，下次登录从首页开始
        try {
          window.sessionStorage.removeItem('zf_redirect');
        } catch (e) {
          // 隐私模式下 sessionStorage 不可用，忽略
        }
        window.location.href = CTX + '/login.html';
      }
      return ZF.post('/auth/logout', null, { silent: false }).then(finish, function () {
        /* 失败提示已由 ZF.request 弹出；401 由 ZF.request 统一跳登录 */
      });
    }
    var ask = null;
    if (confirmText === '' || confirmText === false) {
      ask = null;                                  // 显式豁免
    } else if (typeof confirmText === 'string') {
      ask = confirmText;                           // 自定义文案
    } else {
      ask = '确定要退出登录吗？';                    // ★ 缺省 = 默认文案（安全默认）
    }
    if (ask) {
      return ZF.confirm(ask).then(function (ok) {
        if (ok) {
          return doLogout();
        }
      });
    }
    return doLogout();
  };

  /** 记录来源页（仅留作排查；登录成功后不再回跳来源页，一律按角色进首页） */
  ZF.setRedirect = function () {
    try {
      window.sessionStorage.setItem('zf_redirect', window.location.href);
    } catch (e) {
      // 隐私模式下 sessionStorage 不可用，忽略
    }
  };

  /** 登录失效 / 未登录：清掉来源记录并跳登录页；已经在登录页时不再跳，避免反复刷新 */
  ZF.redirectLogin = function () {
    try {
      window.sessionStorage.removeItem('zf_redirect');
    } catch (e) {
      // 隐私模式下 sessionStorage 不可用，忽略
    }
    // 登录页自身会在加载时校验 /auth/me（未登录必然 401），如果还往 login.html 跳
    // 就会「刷新 → 401 → 再刷新」无限循环，所以已经在登录页直接返回
    if (window.location.pathname === CTX + '/login.html') {
      return;
    }
    window.location.href = CTX + '/login.html';
  };
  /**
   * 登录后的落点：管理员进后台管理，普通用户进前台首页。
   *
   * <p>管理员的登录落点必须是后台，不能停在「和个人用户一致」的前台界面上。</p>
   *
   * @param {Object} user 当前登录用户（可为 null）
   * @returns {string} 站点内的绝对路径
   */
  ZF.homeFor = function (user) {
    return CTX + (user && user.role === 'ADMIN' ? '/admin/index.html' : '/pages/home.html');
  };

  /**
   * 登录 / 注册成功后的跳转：一律按角色进对应首页
   * （普通用户 → 前台首页，管理员 → 后台首页）。
   *
   * <p>不回跳到登录前所在的页面：每次重新登录都从首页开始，避免会话过期后
   * 登录完又落回某个内页（也顺带清掉可能残留的 zf_redirect）。</p>
   *
   * @param {Object} user 登录接口返回的用户对象
   */
  ZF.goAfterLogin = function (user) {
    try {
      window.sessionStorage.removeItem('zf_redirect');
    } catch (e) {
      // 隐私模式下 sessionStorage 不可用，忽略
    }
    window.location.href = ZF.homeFor(user);
  };

  /* ==================================================================
   *  UI 组件
   * ================================================================== */

  /**
   * 顶部轻提示。
   * @param {string} message 提示文案
   * @param {string} [type]  success | error | warn | info
   * @param {number} [duration] 停留毫秒数
   */
  ZF.toast = function (message, type, duration) {
    type = type || 'info';
    duration = duration || 2600;
    var $wrap = $('.zf-toast-wrap');
    if (!$wrap.length) {
      $wrap = $('<div class="zf-toast-wrap"></div>').appendTo('body');
    }
    var icons = { success: 'bi-check-circle-fill', error: 'bi-x-circle-fill', warn: 'bi-exclamation-triangle-fill', info: 'bi-info-circle-fill' };
    var $el = $('<div class="zf-toast zf-toast--' + type + '">' +
      '<i class="bi ' + (icons[type] || icons.info) + '"></i><span></span></div>');
    $el.find('span').text(message);
    $wrap.append($el);
    setTimeout(function () {
      $el.fadeOut(220, function () { $el.remove(); });
    }, duration);
  };

  /**
   * 二次确认。**站内弹窗**，不再用浏览器原生的 window.confirm。
   *
   * 【为什么换掉原生】
   *   · 原生弹窗由浏览器渲染，字体/圆角/按钮样式全都改不了，与整站的视觉体系割裂；
   *   · 它是**阻塞式**的，会冻住整个页面；
   *   · 无法标注「这是危险操作」（删除类确认本该给确定按钮上朱色）。
   * 【为什么调用点一行都不用改】
   *   返回值仍是 Promise<boolean>，签名与原生版完全一致 —— 全站 22 个调用点原样可用。
   *
   * @param {string} message 确认文案。**允许含 HTML**：调用方约定自行 ZF.escape
   *        用户数据后再拼接（与 ZF.toast 一致）；换行符会渲染成 <br>。
   * @param {Object} [opts] { title, okText, cancelText, danger }
   * @returns {Promise<boolean>}
   */
  ZF.confirm = function (message, opts) {
    opts = opts || {};
    return new Promise(function (resolve) {
      // 渐进降级：Bootstrap 不可用时退回原生，保证「能确认」这件事不丢
      if (!window.bootstrap || !window.bootstrap.Modal) {
        resolve(!!window.confirm(message));
        return;
      }
      var settled = false;
      function finish(ok) {
        if (settled) { return; }
        settled = true;
        resolve(!!ok);
      }

      var $host = $('<div class="modal fade zf-confirm" tabindex="-1" aria-hidden="true">' +
        '<div class="modal-dialog modal-dialog-centered zf-confirm__dialog">' +
        '<div class="modal-content">' +
        '<div class="modal-header"><h5 class="modal-title"></h5></div>' +
        '<div class="modal-body"></div>' +
        '<div class="modal-footer">' +
        '<button type="button" class="zf-btn zf-btn--ghost" data-act="cancel"></button>' +
        '<button type="button" class="zf-btn zf-btn--primary" data-act="ok"></button>' +
        '</div></div></div></div>');

      $host.find('.modal-title').text(opts.title || '请确认');
      // 纯文本渲染（不用 .html）：调用方可能把用户可控内容拼进文案（昵称、上传文件名等），
      // 统一按文本展示；换行由 `.zf-confirm .modal-body { white-space: pre-line }` 负责
      $host.find('.modal-body').text(
        String(message === null || message === undefined ? '' : message)
      );
      $host.find('[data-act=cancel]').text(opts.cancelText || '取消');
      // 自动识别“删除/清空”文案：现有调用点无需逐个改，确定按钮自动变朱色且文案写明动作
      var msgText = String(message || '');
      var isDanger = opts.danger === true ||
        (opts.danger !== false && /删除|清空/.test(msgText + ' ' + (opts.title || '')));
      var defaultOkText = isDanger ? (/清空/.test(msgText) ? '确认清空' : '确认删除') : '确定';
      var $ok = $host.find('[data-act=ok]').text(opts.okText || defaultOkText);
      if (isDanger) {
        $ok.removeClass('zf-btn--primary').addClass('zf-btn--danger');
        if (!opts.title) { $host.find('.modal-title').text('请确认操作'); }
      }

      $('body').append($host);
      var inst = new window.bootstrap.Modal($host[0]);

      $host.on('click', '[data-act=ok]', function () { finish(true); inst.hide(); });
      $host.on('click', '[data-act=cancel]', function () { finish(false); inst.hide(); });
      // ESC / 点遮罩 / 任何方式关掉 —— 一律视为取消（对删除类确认是 fail-safe 的方向）
      $host.on('hidden.bs.modal', function () { finish(false); $host.remove(); });
      // 焦点落在「确定」上，回车即确认 —— 与原生 window.confirm 的默认行为保持一致，
      // 避免老用户按回车时预期落空。
      $host.on('shown.bs.modal', function () { $ok.trigger('focus'); });
      inst.show();
    });
  };

  /** HTML 转义，所有来自后端的文本都要过一遍再拼进 DOM，防 XSS */
  ZF.escape = function (text) {
    if (text === null || text === undefined) {
      return '';
    }
    return String(text)
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;')
      .replace(/'/g, '&#39;');
  };

  /** 把换行转成 <br>，用于展示多行回答（先转义再替换） */
  ZF.nl2br = function (text) {
    return ZF.escape(text).replace(/\n/g, '<br>');
  };

  /**
   * 截断文本。
   * 【重要】纯文本场景可直接使用；但**要插入 HTML 时必须先 ZF.escape 再截断**，
   * 否则会把 `&amp;` 之类的实体从中间切断（如 escape('A & B') = 'A &amp; B'，
   * 截 8 字 → 'A &amp; …'），反向断出一个非法实体被浏览器渲染成乱码。
   * @param {string} text 原文
   * @param {number} len 保留字符数
   */
  ZF.truncate = function (text, len) {
    if (!text) {
      return '';
    }
    var s = String(text);
    return s.length > len ? s.substring(0, len) + '…' : s;
  };

  /**
   * 复制文本到剪贴板（优先使用 Clipboard API，不可用时退回 execCommand）。
   * @param {string} text 待复制文本
   * @param {string} [successText] 成功后的提示文案，默认「已复制」
   */
  ZF.copyText = function (text, successText) {
    var onOk = function () { ZF.toast(successText || '已复制', 'success'); };
    var onFail = function () { ZF.toast('复制失败，请手动选择文本', 'error'); };
    var fallback = function () {
      var ta = document.createElement('textarea');
      ta.value = text == null ? '' : String(text);
      ta.setAttribute('readonly', 'readonly');
      ta.style.position = 'fixed';
      ta.style.opacity = '0';
      document.body.appendChild(ta);
      ta.select();
      try {
        if (document.execCommand('copy')) { onOk(); } else { onFail(); }
      } catch (e) {
        onFail();
      }
      document.body.removeChild(ta);
    };
    if (navigator.clipboard && navigator.clipboard.writeText) {
      navigator.clipboard.writeText(text == null ? '' : String(text)).then(onOk).catch(fallback);
    } else {
      fallback();
    }
  };

  /**
   * 日期时间格式化：把后端的 'yyyy-MM-dd HH:mm:ss' 转成可读展示。
   * @param {string} value 时间字符串
   * @param {boolean} [withTime] 是否保留时分
   */
  ZF.formatDate = function (value, withTime) {
    if (!value) {
      return '';
    }
    var s = String(value).replace('T', ' ');
    return withTime === false ? s.substring(0, 10) : s.substring(0, 16);
  };

  /**
   * 数字滚动：把元素文本从起始值补间到目标值。
   *
   * 参考 Art Design Pro 的 ArtCountTo：easeOutExpo 缓动收尾干净；
   * 运行期间用等宽数字，宽度不抖（--zf-font-mono 已保证）。
   * 用 requestAnimationFrame 逐帧改文本 —— 不能用 CSS 动画，因为文本内容要连续变化。
   *
   * 注意：同一元素上重复调用会取消上一次，避免快速刷新时数字乱跳；
   *       prefers-reduced-motion: reduce 时直接落终值，不做补间。
   *
   * @param {Element|jQuery} el 目标元素（textContent 会被整体替换）
   * @param {number} target     目标值
   * @param {Object} [opts]     { from 起始值, duration 时长ms, decimals 小数位, onDone 回调 }
   */
  ZF.countTo = function (el, target, opts) {
    var node = (el && el.jquery) ? el[0] : el;
    if (!node) { return; }
    target = Number(target);
    if (isNaN(target)) { return; }
    opts = opts || {};

    var dec = opts.decimals === undefined ? 0 : opts.decimals;
    function fmt(v) {
      var s = dec > 0 ? v.toFixed(dec) : String(Math.round(v));
      return s.replace(/\B(?=(\d{3})+(?!\d))/g, ',');
    }

    var reduce = false;
    try {
      reduce = !!(window.matchMedia && window.matchMedia('(prefers-reduced-motion: reduce)').matches);
    } catch (e) { reduce = false; }
    if (reduce || !window.requestAnimationFrame) {
      node.textContent = fmt(target);
      if (typeof opts.onDone === 'function') { opts.onDone(); }
      return;
    }

    if (node.__zfRaf) { window.cancelAnimationFrame(node.__zfRaf); node.__zfRaf = 0; }

    var from = opts.from === undefined ? 0 : (Number(opts.from) || 0);
    var dur = opts.duration === undefined ? 1200 : (Number(opts.duration) || 1200);
    var t0 = null;

    function frame(ts) {
      if (t0 === null) { t0 = ts; }
      var p = dur > 0 ? Math.min(1, (ts - t0) / dur) : 1;
      // easeOutExpo：p 到 1 时 1-2^-10 已极接近 1，故显式钳到 1
      var e = p >= 1 ? 1 : 1 - Math.pow(2, -10 * p);
      node.textContent = fmt(from + (target - from) * e);
      if (p < 1) {
        node.__zfRaf = window.requestAnimationFrame(frame);
      } else {
        node.__zfRaf = 0;
        node.textContent = fmt(target);
        if (typeof opts.onDone === 'function') { opts.onDone(); }
      }
    }
    node.__zfRaf = window.requestAnimationFrame(frame);
  };

  /** 金额千分位 */
  ZF.money = function (value) {
    if (value === null || value === undefined || value === '') {
      return '0';
    }
    var n = Number(value);
    if (isNaN(n)) {
      return String(value);
    }
    return n.toFixed(n % 1 === 0 ? 0 : 2).replace(/\B(?=(\d{3})+(?!\d))/g, ',');
  };

  /**
   * 渲染分页控件。
   * @param {jQuery|string} container 容器
   * @param {Object} page { pageNum, pageSize, total, pages }
   * @param {Function} onChange 点击页码的回调，参数为新的 pageNum
   */
  ZF.renderPager = function (container, page, onChange) {
    var $c = $(container);
    var pages = page.pages || 0;
    var current = page.pageNum || 1;
    if (pages <= 0) {
      $c.empty();
      return;
    }
    var html = ['<div class="zf-pager">'];
    html.push('<span class="zf-pager__info">共 ' + page.total + ' 条，第 ' + current + ' / ' + pages + ' 页</span>');
    html.push('<button class="zf-pager__btn" data-page="' + (current - 1) + '"' + (current <= 1 ? ' disabled' : '') + '>上一页</button>');

    var start = Math.max(1, current - 2);
    var end = Math.min(pages, start + 4);
    start = Math.max(1, end - 4);
    for (var i = start; i <= end; i++) {
      html.push('<button class="zf-pager__btn' + (i === current ? ' zf-pager__btn--active' : '') +
        '" data-page="' + i + '">' + i + '</button>');
    }
    html.push('<button class="zf-pager__btn" data-page="' + (current + 1) + '"' + (current >= pages ? ' disabled' : '') + '>下一页</button>');
    html.push('</div>');
    $c.html(html.join(''));

    $c.off('click.zfpager').on('click.zfpager', '.zf-pager__btn', function () {
      var target = parseInt($(this).data('page'), 10);
      if (!$(this).prop('disabled') && target >= 1 && target <= pages && target !== current) {
        onChange(target);
      }
    });
  };

  /** 渲染空态 */
  ZF.renderEmpty = function (container, text) {
    $(container).html('<div class="zf-empty"><i class="bi bi-inbox zf-empty__icon"></i>' +
      ZF.escape(text || '暂无数据') + '</div>');
  };

  /** 渲染加载中 */
  ZF.renderLoading = function (container, text) {
    $(container).html('<div class="zf-loading"><span class="spinner-border spinner-border-sm"></span> ' +
      ZF.escape(text || '加载中…') + '</div>');
  };

  /* ==================================================================
   *  锚点定位（指标卡跳转到页面具体区块）
   * ================================================================== */

  /**
   * 平滑滚动到指定锚点元素，并短暂高亮目标区块。
   * @param {string} [hash] 锚点（含或不含 #），缺省取地址栏 hash
   * @param {Object} [opts] { offset: 顶部固定栏预留高度，默认 74 }
   * @returns {boolean} 是否找到目标元素
   */
  ZF.scrollToAnchor = function (hash, opts) {
    opts = opts || {};
    var id = String(hash || window.location.hash || '').replace(/^#/, '');
    if (!id) {
      return false;
    }
    var el = document.getElementById(id);
    if (!el) {
      return false;
    }
    var offset = opts.offset === undefined ? 74 : opts.offset;
    var top = el.getBoundingClientRect().top +
      (window.pageYOffset || document.documentElement.scrollTop) - offset;
    window.scrollTo({ top: top > 0 ? top : 0, behavior: 'smooth' });
    // 重放高亮动画：先移除并强制重排，避免连续点击时动画不触发
    el.classList.remove('zf-anchor-flash');
    void el.offsetWidth;
    el.classList.add('zf-anchor-flash');
    window.setTimeout(function () { el.classList.remove('zf-anchor-flash'); }, 1600);
    return true;
  };

  /**
   * 页面初始化完成后处理地址栏锚点。
   * 需在异步数据渲染完成后再调用，否则页面高度变化会导致定位偏移。
   * @param {Object} [opts] 透传给 ZF.scrollToAnchor
   */
  ZF.handleHashAnchor = function (opts) {
    if (!window.location.hash) {
      return;
    }
    // 等待一帧，确保列表渲染后的高度已生效
    window.setTimeout(function () { ZF.scrollToAnchor(null, opts); }, 60);
  };

  /**
   * 让容器内的站内锚点链接（如指标卡跳本页收藏区）平滑滚动而非瞬间跳转。
   * @param {jQuery|string} container 事件委托的容器，缺省为 document
   */
  ZF.bindAnchorLinks = function (container) {
    $(container || document).on('click.zfanchor', 'a[href^="#"]', function (e) {
      var hash = $(this).attr('href');
      if (hash.length < 2) {
        return;
      }
      if (ZF.scrollToAnchor(hash)) {
        e.preventDefault();
        // 同步地址栏，便于刷新后仍停留在该区块
        if (window.history && window.history.replaceState) {
          window.history.replaceState(null, '', hash);
        }
      }
    });
  };

  /** 风险等级 → 徽标样式 */
  ZF.riskBadge = function (level) {
    var map = { '高': 'high', '中': 'mid', '低': 'low' };
    var cls = map[level] || 'primary';
    return '<span class="zf-badge zf-badge--' + cls + '">' + ZF.escape(level || '未知') + '风险</span>';
  };

  /**
   * 轻量表单校验。
   * @param {jQuery} $form 表单 jQuery 对象
   * @param {Object} rules 规则 { 字段id: { required, min, max, pattern, message } }
   * @returns {boolean} 是否全部通过
   */
  ZF.validate = function ($form, rules) {
    var ok = true;
    Object.keys(rules).forEach(function (name) {
      var rule = rules[name];
      var $input = $form.find('[name="' + name + '"]');
      var $field = $input.closest('.zf-field');
      var value = $.trim($input.val() || '');
      var error = '';

      if (rule.required && !value) {
        error = rule.message || '该项不能为空';
      } else if (value && rule.min && value.length < rule.min) {
        error = '长度不能少于 ' + rule.min + ' 位';
      } else if (value && rule.max && value.length > rule.max) {
        error = '长度不能超过 ' + rule.max + ' 位';
      } else if (value && rule.pattern && !rule.pattern.test(value)) {
        error = rule.message || '格式不正确';
      }

      $field.toggleClass('zf-field--invalid', !!error);
      if (error) {
        $field.find('.zf-form-error').text(error);
        ok = false;
      }
    });
    return ok;
  };

  /** 清空表单校验状态 */
  ZF.clearValidate = function ($form) {
    $form.find('.zf-field--invalid').removeClass('zf-field--invalid');
  };

  /* ==================================================================
   *  侧边栏渲染（所有内页共用）
   * ================================================================== */

  /** 导航配置 */
  var NAV = [
    { key: 'home', text: '首页', icon: 'bi-house', href: '/pages/home.html' },
    { key: 'qa', text: '智能法律问答', icon: 'bi-chat-square-text', href: '/pages/qa.html' },
    { key: 'court', text: 'AI小法庭', icon: 'bi-bank', href: '/pages/court.html' },
    { key: 'contract', text: '合同智能审查', icon: 'bi-file-earmark-check', href: '/pages/contract-review.html' },
    { key: 'doc', text: '法律文书起草', icon: 'bi-pencil-square', href: '/pages/doc-drafting.html' },
    { key: 'knowledge', text: '普法知识广场', icon: 'bi-journal-text', href: '/pages/knowledge.html' },
    { key: 'law', text: '法律法规库', icon: 'bi-book', href: '/pages/law-library.html' },
    { key: 'profile', text: '个人中心', icon: 'bi-person-circle', href: '/pages/profile.html' }
  ];

  /**
   * 窄屏侧边栏抽屉：汉堡按钮展开/收起，点遮罩 / 点导航项 / 按 Esc 关闭。
   *
   * <p>≤1100px 时 CSS 把侧栏移出屏外，如果页面不提供入口，平板 / 小屏笔记本 /
   * 半屏窗口下的用户会彻底失去导航。按钮与遮罩的样式早已在 app.css 就位，
   * 这里补齐 DOM（renderTopbar 的汉堡按钮、renderSidebar 的遮罩）与交互。</p>
   */
  function bindSidebarDrawer() {
    var $sidebar = $('.zf-sidebar');
    var $scrim = $('.zf-sidebar__scrim');

    function setOpen(open) {
      $sidebar.toggleClass('zf-sidebar--open', open);
      $scrim.toggleClass('zf-sidebar__scrim--show', open);
      $('#zf-sidebar-toggle')
        .attr('aria-expanded', open ? 'true' : 'false')
        .attr('aria-label', open ? '收起导航' : '展开导航')
        .attr('title', open ? '收起导航' : '展开导航');
    }

    function close() {
      setOpen(false);
    }

    $(document).off('.zfdrawer')
      .on('click.zfdrawer', '#zf-sidebar-toggle', function () {
        setOpen(!$sidebar.hasClass('zf-sidebar--open'));
      })
      .on('click.zfdrawer', '.zf-sidebar__scrim', close)
      .on('click.zfdrawer', '.zf-sidebar .zf-nav', close)
      .on('keydown.zfdrawer', function (e) {
        if (e.key === 'Escape' || e.keyCode === 27) {
          close();
        }
      });

    // 抽屉打开时把窗口拉宽回桌面布局：必须收掉遮罩，否则遮罩仍盖在内容上
    $(window).off('resize.zfdrawer').on('resize.zfdrawer', function () {
      if (window.innerWidth > 1100) {
        close();
      }
    });
  }

  /**
   * 更新侧栏当前项高亮（不重建侧栏 DOM，供站内无刷新切换复用）。
   * @param {string} activeKey 当前页面的导航 key
   */
  ZF.updateSidebarActive = function (activeKey) {
    var $navs = $('.zf-sidebar .zf-nav');
    $navs.removeClass('zf-nav--active');
    if (activeKey) {
      $navs.filter('[data-nav-key="' + activeKey + '"]').addClass('zf-nav--active');
    }
  };

  /**
   * 渲染共享侧边栏。
   * @param {string} activeKey 当前高亮的导航 key
   * @param {Object} [user] 当前用户，传入后底部显示管理员入口
   */

  ZF.renderSidebar = function (activeKey, user) {
    if ($('.zf-sidebar').length) {
      // 站内无刷新切换时侧栏常驻，只移动当前项高亮，不重建 DOM
      ZF.updateSidebarActive(activeKey);
      return;
    }
    var html = ['<aside class="zf-sidebar" id="zf-sidebar">'];
    html.push('<div class="zf-sidebar__brand">');
    html.push('<div class="zf-sidebar__mark"><img src="' + CTX + '/favicon.svg?v=20261021c" alt="" width="40" height="40"></div>');
    html.push('<div><h1 class="zf-sidebar__name">职小法</h1>');
    html.push('<p class="zf-sidebar__slogan">职场新人的智能法律伙伴</p></div></div>');
    html.push('<div class="zf-sidebar__label">功能导航</div>');
    html.push('<nav class="zf-sidebar__nav">');
    NAV.forEach(function (item) {
      html.push('<a class="zf-nav' + (item.key === activeKey ? ' zf-nav--active' : '') +
        '" data-nav-key="' + item.key + '" href="' + CTX + item.href + '">' +
        '<i class="bi ' + item.icon + ' zf-nav__icon"></i>' +
        ZF.escape(item.text) + '</a>');
    });
    if (user && user.role === 'ADMIN') {
      html.push('<a class="zf-nav" href="' + CTX + '/admin/index.html">' +
        '<i class="bi bi-speedometer2 zf-nav__icon"></i>后台管理</a>');
    }
    html.push('</nav>');
    // 侧栏底部**刻意留空**。这里原本挂着「为职场新人提供基于法规库的智能法律服务 /
    // 课程设计 · DAO-Service-Servlet 分层架构」——
    //   ①「分层架构」是开发说明，不该出现在面向使用者的界面上；
    //   ② 上一句与品牌区的 slogan「职场新人的智能法律伙伴」是同一件事说两遍。
    // 按「每个元素只干一件事」的原则整块移除。
    html.push('</aside>');
    $('.zf-app').prepend(html.join(''));

    // 窄屏抽屉遮罩（与管理端一致）：点击遮罩关闭侧边栏
    if (!$('.zf-sidebar__scrim').length) {
      $('.zf-app').append('<div class="zf-sidebar__scrim"></div>');
    }
    bindSidebarDrawer();
  };

  /**
   * 渲染顶部栏（标题 + 用户区 + 退出）。
   * @param {Object} conf { title, sub }
   * @param {Object} user 当前登录用户
   */
  ZF.renderTopbar = function (conf, user) {
    var $top = $('.zf-topbar');
    if (!$top.length) {
      return;
    }
    $top.html(
      // 汉堡按钮：仅窄屏显示（CSS 控制），展开侧边栏抽屉
      '<button class="zf-topbar__menu" id="zf-sidebar-toggle" type="button" ' +
      'aria-label="展开导航" aria-controls="zf-sidebar" aria-expanded="false" ' +
      'title="展开导航"><i class="bi bi-list"></i></button>' +
      '<div><h2 class="zf-topbar__title">' + ZF.escape(conf.title || '') + '</h2>' +
      (conf.sub ? '<p class="zf-topbar__sub">' + ZF.escape(conf.sub) + '</p>' : '') + '</div>' +
      '<div class="zf-topbar__spacer"></div>' +
      '<div class="zf-topbar__user">' +
      '<i class="bi bi-person-circle"></i>' +
      '<span>' + ZF.escape(user ? (user.nickname || user.username) : '') + '</span>' +
      (user && user.role === 'ADMIN' ? '<span class="zf-badge zf-badge--primary">管理员</span>' : '') +
      '</div>' +
      '<button class="zf-btn zf-btn--ghost zf-btn--sm" id="zf-logout">' +
      '<i class="bi bi-box-arrow-right"></i>退出</button>'
    );
    $top.off('click.zflogout').on('click.zflogout', '#zf-logout', function () {
      // 原来这里没传确认文案 → 点一下直接退出，没有挽回余地。
      // 管理端一直是有确认的（见 admin-common.js），用户端漏了。
      ZF.logout('确定要退出登录吗？');
    });
  };

  /**
   * 内页初始化：校验登录 → 渲染侧边栏与顶栏。
   * @param {Object} conf { active: 导航key, title, sub, needAdmin }
   * @returns {Promise<Object>} 当前用户
   */
  ZF.initPage = function (conf) {
    return ZF.requireLogin(conf.needAdmin).then(function (user) {
      ZF.renderSidebar(conf.active, user);
      ZF.renderTopbar({ title: conf.title, sub: conf.sub }, user);
      return user;
    });
  };

  /**
   * 绑定「回车提交」与「按钮 loading」等通用交互。
   * @param {jQuery} $btn 按钮
   * @param {boolean} loading 是否进入加载态
   * @param {string} [text] 加载态文案
   */
  ZF.btnLoading = function ($btn, loading, text) {
    if (loading) {
      // 只在「从非加载态进入加载态」时记录原始文案：加载期间再次调用（如「启动中…」→「同步中…」、
      // 轮询中反复刷新文案）不能把加载态 HTML 覆盖进 origin，否则恢复时按钮会卡在「转圈 + 同步中…」。
      if ($btn.data('loading') !== true) {
        $btn.data('origin', $btn.html());
      }
      $btn.data('loading', true).prop('disabled', true)
        .html('<span class="spinner-border spinner-border-sm"></span>' + (text || '处理中…'));
    } else {
      $btn.data('loading', false).prop('disabled', false)
        .html($btn.data('origin') || $btn.html());
    }
  };

  /* ==================================================================
   *  Tab 分段控件（视同组互斥内容切换，用于工作台左栏「填写 / 记录」）
   *  不依赖 Bootstrap 的 data-bs-toggle，避免与其 JS bundle 行为耦合
   * ================================================================== */

  /**
   * 初始化一个 Tab 组：代理点击与键盘，同步 aria 与面板显隐。
   *
   * <p>面板的查找范围由 tablist 最近的 [data-panel-scope] 祖先决定，
   * 因此面板必须与该容器同层；未找到时回退到 tablist 的父级。</p>
   *
   * @param {jQuery|string|Element} rootEl tablist 容器（.zf-tabs）
   * @param {Object} [options] 配置
   *        {string}   [value]     初始选中项（data-name 或元素 id），缺省取 aria-selected=true 的项
   *        {boolean}  [preserve]  是否保留面板 DOM，默认 true（仅切显隐）
   *        {Function} [onChange]  切换回调 function (name, prevName)
   * @returns {Object|null} { select, getValue, destroy }，容器不存在时返回 null
   */
  ZF.tabs = function (rootEl, options) {
    var opts = options || {};
    var $root = $(rootEl);
    if (!$root.length) {
      return null;
    }
    var ns = '.zftabs';
    var $scope = $root.closest('[data-panel-scope]');
    var $panelHost = $scope.length ? $scope : $root.parent();
    var $tabs = $root.find('.zf-tabs__tab');
    var preserve = opts.preserve !== false;
    var current = null;

    /** 取某个 tab 对应的面板元素 */
    function panelOf($tab) {
      var id = $tab.attr('aria-controls');
      return id ? $panelHost.find('#' + id) : $();
    }

    /** tab 的名称：优先 data-name，退化到元素 id */
    function nameOf($tab) {
      return $tab.data('name') || $tab[0].id;
    }

    /** 可用（未禁用）的 tab，键盘游走时跳过禁用项 */
    function enabledTabs() {
      return $tabs.filter(function () {
        return !(this.disabled || $(this).attr('aria-disabled') === 'true');
      });
    }

    /**
     * 选中指定名称的 tab。
     * @param {string} name tab 的 data-name 或 id
     * @param {boolean} [focus] 是否把焦点移到该 tab（键盘操作为 true）
     */
    function select(name, focus) {
      var $tab = $tabs.filter(function () { return nameOf($(this)) === name; }).first();
      if (!$tab.length || $tab.prop('disabled')) {
        return;
      }
      if (name === current) {
        if (focus) { $tab.trigger('focus'); }
        return;
      }
      var prev = current;
      $tabs.each(function () {
        var $t = $(this);
        var isOn = $t[0] === $tab[0];
        $t.toggleClass('zf-tabs__tab--active', isOn).attr('aria-selected', isOn ? 'true' : 'false');
        // roving tabindex：整组只留一个可 Tab 停留的项
        $t.attr('tabindex', isOn ? '0' : '-1');
        var $p = panelOf($t);
        if (!$p.length) {
          return;
        }
        $p.toggleClass('zf-tabs__panel--active', isOn);
        $p.prop('hidden', !isOn);
        if (!preserve && !isOn) {
          $p.empty();
        }
      });
      current = name;
      if (focus) { $tab.trigger('focus'); }
      if (typeof opts.onChange === 'function') {
        opts.onChange(name, prev);
      }
    }

    // 点击：事件委托，避免逐个绑定
    $root.off('click' + ns, '.zf-tabs__tab').on('click' + ns, '.zf-tabs__tab', function () {
      select(nameOf($(this)), false);
    });

    // 键盘：←/→/↑/↓ 与 Home/End 走 roving 焦点；Enter/Space 由 button 原生触发 click
    $root.off('keydown' + ns, '.zf-tabs__tab').on('keydown' + ns, '.zf-tabs__tab', function (e) {
      var key = e.key || e.which;
      var list = enabledTabs();
      var idx = list.index(this);
      var next = null;
      if (key === 'ArrowRight' || key === 39 || key === 'ArrowDown' || key === 40) {
        next = list.eq((idx + 1) % list.length);
      } else if (key === 'ArrowLeft' || key === 37 || key === 'ArrowUp' || key === 38) {
        next = list.eq((idx + list.length - 1) % list.length);
      } else if (key === 'Home' || key === 36) {
        next = list.first();
      } else if (key === 'End' || key === 35) {
        next = list.last();
      } else {
        return;
      }
      e.preventDefault();
      if (next && next.length) {
        // 项数少时「聚焦即选中」比「聚焦后按 Enter」少一步
        select(nameOf(next), true);
      }
    });

    var initial = opts.value;
    if (!initial) {
      var $on = $tabs.filter('[aria-selected="true"]').first();
      initial = $on.length ? nameOf($on) : null;
    }
    if (!initial && $tabs.length) {
      initial = nameOf($tabs.first());
    }
    if (initial) {
      select(initial, false);
    } else {
      $tabs.attr('tabindex', '-1');
      $tabs.first().attr('tabindex', '0');
    }

    return {
      select: function (name) { select(name, false); },
      getValue: function () { return current; },
      destroy: function () { $root.off(ns); }
    };
  };

  /**
   * 更新 Tab 上的计数徽标（工作台记录数量）。
   * @param {jQuery|string} $tab 目标 tab 元素
   * @param {number} count 数量，非正数时隐藏徽标
   */
  ZF.tabCount = function ($tab, count) {
    var $badge = $($tab).find('.zf-tabs__count');
    var n = Number(count) || 0;
    if (n > 0) {
      $badge.text(n).removeAttr('hidden');
    } else {
      $badge.text('').attr('hidden', 'hidden');
    }
  };

  /* ==================================================================
   *  空值占位与日期封装
   *  管理端表格里后端字段常为空，统一用 '-' 占位，避免出现「undefined」。
   * ================================================================== */

  /**
   * 空值占位：undefined / null / '' 一律返回 '-'，其余原样返回。
   * 注意本函数**只做占位、不做转义**，拼 HTML 时请外面再套 ZF.escape。
   *
   * @param {*} v 待判断的值
   * @returns {*} 原值或 '-'
   */
  ZF.orDash = function (v) {
    return (v === undefined || v === null || v === '') ? '-' : v;
  };

  /**
   * 日期格式化封装（仅日期，不含时分）。
   * @param {*} v 时间戳 / 日期串
   * @returns {string} 形如 2026-09-21，无法解析时为 '-'
   */
  ZF.dtDate = function (v) {
    return ZF.formatDate(v === undefined || v === null ? '' : v, false) || '-';
  };

  /* ==================================================================
   *  分类候选（管理端下拉共用）
   *  统一由常量提供候选，避免各页手输产生杂乱分类。
   * ================================================================== */

  /** 职场法律分类（文章 / 法律共用，与法条库语义保持一致） */
  ZF.WORK_CATEGORIES = ['劳动合同', '劳动报酬', '工作时间与休息休假', '社会保险', '解除与终止', '保密与竞业限制', '其他'];

  /** 题库分类：职场分类之外还按「试用期」单独成类 */
  ZF.QUIZ_CATEGORIES = ZF.WORK_CATEGORIES.concat(['试用期']);

  /**
   * 文书模板分类。注意它与职场分类**不是同一维度** ——
   * 模板是按文书性质划分的（函件 / 申请 / 通知 / 仲裁），不是按法律领域。
   */
  ZF.TEMPLATE_CATEGORIES = ['函件', '申请', '通知', '仲裁', '协议', '其他'];

  /**
   * 生成分类下拉的 <option> 串。
   *
   * @param {Array<string>} options  分类候选
   * @param {string} [allLabel]      非空时在最前面加一个空值选项（筛选栏用，如「全部分类」）；
   *                                 表单里不传，避免出现「空分类」
   * @param {Array<string>} [extra]  需要额外补进来的历史值（老数据里的分类，
   *                                 避免编辑时丢失或筛不到）
   * @returns {string} option HTML
   */
  ZF.categoryOptions = function (options, allLabel, extra) {
    var all = (options || []).slice();
    (extra || []).forEach(function (c) {
      if (c && all.indexOf(c) < 0) {
        all.push(c);
      }
    });
    var html = allLabel ? '<option value="">' + ZF.escape(allLabel) + '</option>' : '';
    all.forEach(function (c) {
      html += '<option value="' + ZF.escape(c) + '">' + ZF.escape(c) + '</option>';
    });
    return html;
  };

  /* ==================================================================
   *  问答状态徽标
   * ================================================================== */

  /** 问答状态：1=已回答 / 0=待回答 */
  ZF.qaStatusBadge = function (status) {
    return (status === 1 || status === '1')
      ? '<span class="zf-badge zf-badge--ok">已回答</span>'
      : '<span class="zf-badge zf-badge--mid">待回答</span>';
  };

  /* ==================================================================
   *  管理端筛选与详情弹窗
   * ================================================================== */

  /**
   * 读取筛选区里所有带 [data-filter] 的控件值，拼成查询参数。
   * 便于各管理页统一「筛选 → 刷新表格」的写法。
   *
   * @param {string} scope 筛选区选择器，如 '#user-filter'
   * @returns {Object} { 字段名: 值 }，空值会被过滤掉
   */
  ZF.filterParams = function (scope) {
    var out = {};
    $(scope).find('[data-filter]').each(function () {
      var v = $.trim($(this).val() || '');
      if (v !== '') {
        out[$(this).data('filter')] = v;
      }
    });
    return out;
  };

  /**
   * 打开一个只读的详情弹窗（复用 Bootstrap Modal，内容由调用方拼好）。
   *
   * @param {string} modalSelector 弹窗容器选择器（Bootstrap modal）
   * @param {string} title 弹窗标题
   * @param {string} bodyHtml 正文 HTML（调用方负责转义）
   */
  ZF.showDetailModal = function (modalSelector, title, bodyHtml) {
    var $m = $(modalSelector);
    $m.find('.modal-title').text(title || '详情');
    $m.find('.modal-body').html(bodyHtml || '');
    var inst = window.bootstrap && window.bootstrap.Modal.getInstance($m[0]);
    if (inst) {
      inst.show();
    } else if (window.bootstrap) {
      new window.bootstrap.Modal($m[0]).show();
    }
  };

  /* ==================================================================
   *  站内无刷新切换（SPA 式局部切换）
   *
   *  背景：每个功能页都是独立 HTML（支持深链、每页独立脚本），点侧栏原本每次都整页
   *  重新加载：文档重新请求 → 脚本重新执行 → 侧栏由 JS 重新注入，观感就是「闪一下」。
   *  做法：拦截站内 .html 链接，fetch 目标页 HTML 后只替换 body（同类型外壳的侧栏
   *  与遮罩 DOM 原样保留不重建），再按顺序补加载缺失的外链脚本、执行内联脚本，
   *  并用 history.pushState 更新地址栏，支持后退 / 前进。
   *
   *  约束与清理：各页留在 document / window 上的委托事件、定时器、原生监听需要
   *  在离页时释放 —— 页面脚本通过 ZF.onPageLeave(fn) 登记；ZF.request 会按页面
   *  代号丢弃旧页面迟到的响应。登录页 / 根入口页不启用本机制。
   * ================================================================== */

  /** 离开当前页面时要执行的清理函数 */
  var pageCleanups = [];

  /** 页面代号：每次切换递增，ZF.request 用它丢弃旧页面的迟到响应 */
  ZF._pageGen = 0;

  /**
   * 登记「离开当前页面」时的清理动作（定时器、原生监听、委托事件、图表实例等）。
   * @param {Function} fn 清理函数
   */
  ZF.onPageLeave = function (fn) {
    if (typeof fn === 'function') { pageCleanups.push(fn); }
  };

  /** 依次执行并清空本页登记的清理函数（单个失败不影响其余） */
  function runPageCleanups() {
    var list = pageCleanups;
    pageCleanups = [];
    for (var i = 0; i < list.length; i++) {
      try { list[i](); } catch (e) { /* 清理失败不阻断切换 */ }
    }
  }

  /** 已加载过的外链脚本（绝对地址 → true），切页时同名脚本不重复加载 */
  var loadedScripts = {};

  /** 把相对地址解析为绝对地址 */
  function toAbsUrl(u, base) {
    try { return new URL(u, base || window.location.href).href; } catch (e) { return ''; }
  }

  /** 首屏文档里已有的外链脚本登记为已加载 */
  (function () {
    if (!document.querySelectorAll) { return; }
    var ss = document.querySelectorAll('script[src]');
    for (var i = 0; i < ss.length; i++) {
      var u = toAbsUrl(ss[i].getAttribute('src'));
      if (u) { loadedScripts[u] = true; }
    }
  })();

  /**
   * 补齐目标页 head 里有、当前文档还没有的样式表（如后台表格页的 bootstrap-table.min.css）。
   * @param {Document} doc 目标页解析结果
   * @param {string} baseUrl 目标页绝对地址
   */
  function ensureStyles(doc, baseUrl) {
    var links = doc.querySelectorAll('link[rel="stylesheet"]');
    for (var i = 0; i < links.length; i++) {
      var abs = toAbsUrl(links[i].getAttribute('href') || '', baseUrl);
      if (!abs) { continue; }
      var exist = false;
      var cur = document.head.querySelectorAll('link[rel="stylesheet"]');
      for (var j = 0; j < cur.length; j++) {
        if (cur[j].href === abs) { exist = true; break; }
      }
      if (!exist) {
        var nl = document.createElement('link');
        nl.rel = 'stylesheet';
        nl.href = abs;
        document.head.appendChild(nl);
      }
    }
    // 目标页 <head> 里的内联 <style>（如法律法规库双栏阅读器、文书起草 AI 工作台）：
    // 无刷新切页只替换 body，不会带入目标页的 <style>，此前会导致整页变裸样式。
    // 先移除上一页由 SPA 注入的样式，再按原样注入目标页的每一块 <style>（各页样式均带专属前缀，互不影响）。
    var oldInline = document.head.querySelectorAll('style[data-zf-page-style]');
    for (var k = 0; k < oldInline.length; k++) {
      if (oldInline[k].parentNode) { oldInline[k].parentNode.removeChild(oldInline[k]); }
    }
    var inlineStyles = doc.querySelectorAll('style');
    for (var m = 0; m < inlineStyles.length; m++) {
      var cssText = inlineStyles[m].textContent || '';
      if (!$.trim(cssText)) { continue; }
      var ns = document.createElement('style');
      ns.setAttribute('data-zf-page-style', '1');
      ns.textContent = cssText;
      document.head.appendChild(ns);
    }
  }

  /** 地址去掉 #hash 部分 */
  function stripHash(u) {
    var i = u.indexOf('#');
    return i >= 0 ? u.substring(0, i) : u;
  }

  /**
   * 按顺序执行目标页的脚本：外链脚本缺什么补什么（已加载的跳过、按序等待加载完成），
   * 内联脚本逐个插入文档执行（innerHTML 写入的脚本不会自动执行）。
   * @param {Array<{src: string, code: string}>} list 脚本清单
   * @param {Function} done 全部执行完回调
   */
  function runScripts(list, done) {
    var i = 0;
    function next() {
      if (i >= list.length) { done(); return; }
      var item = list[i++];
      if (item.src) {
        if (loadedScripts[item.src]) { next(); return; }
        var s = document.createElement('script');
        s.src = item.src;
        s.onload = function () { loadedScripts[item.src] = true; next(); };
        s.onerror = function () { next(); };
        document.head.appendChild(s);
        return;
      }
      try {
        var inline = document.createElement('script');
        inline.text = item.code;
        (document.body || document.head).appendChild(inline);
        if (inline.parentNode) { inline.parentNode.removeChild(inline); }
      } catch (e) {
        if (window.console && console.error) { console.error('[ZF] 页面脚本执行失败', e); }
      }
      next();
    }
    next();
  }

  /** 导航序号：快速连点时只让最后一次生效 */
  var navSeq = 0;
  /** 最近一次加载完成的完整地址（含 hash），用于识别 popstate 里「只改 hash」 */
  var currentURL = window.location.href;

  /**
   * 把抓取到的新页面 HTML 应用到当前文档。
   * @param {string} html 目标页 HTML
   * @param {string} target 目标页绝对地址
   * @param {string} mode push | replace | pop
   * @param {number|null} restoreScroll 后退 / 前进时要恢复的滚动位置
   * @returns {boolean} false 表示目标页结构不符，由调用方退回整页跳转
   */
  function applyPage(html, target, mode, restoreScroll) {
    var doc;
    try { doc = new DOMParser().parseFromString(html, 'text/html'); } catch (e) { doc = null; }
    if (!doc || !doc.body || !doc.querySelector('.zf-app .zf-main')) { return false; }

    var targetAdmin = /(^|\s)zf-admin-page(\s|$)/.test(doc.body.className || '');

    // 旧页面清理（定时器 / 原生监听 / 委托事件 / 图表与表格实例），并让旧请求作废
    runPageCleanups();
    ZF._pageGen = (ZF._pageGen || 0) + 1;

    // 外壳：同为用户端或同为管理端时，侧栏与遮罩 DOM 原样保留，只换内容与顶栏
    // 用户端侧栏带 id、管理端侧栏没有 id，统一按类名取
    var oldSidebar = document.querySelector('.zf-sidebar');
    var oldScrim = document.querySelector('.zf-sidebar__scrim');
    var oldIsAdmin = !!(oldSidebar && /(^|\s)zf-admin-sidebar(\s|$)/.test(oldSidebar.className || ''));
    var keepSidebar = !!oldSidebar && oldIsAdmin === targetAdmin;
    function tidyCls(el, dropCls) {
      if (!el) { return; }
      var cs = (' ' + (el.className || '') + ' ').replace(' ' + dropCls + ' ', ' ');
      el.className = $.trim(cs.replace(/\s+/g, ' '));
      if (el.parentNode) { el.parentNode.removeChild(el); }
    }
    tidyCls(oldSidebar, 'zf-sidebar--open');
    tidyCls(oldScrim, 'zf-sidebar__scrim--show');
    if (!keepSidebar) { oldSidebar = null; oldScrim = null; }

    // 样式表补齐（如后台表格页样式）
    ensureStyles(doc, target);

    // 取出目标页脚本：innerHTML 写入的脚本不会执行，需按顺序手动执行
    var scripts = [];
    var scriptNodes = doc.body.querySelectorAll('script');
    for (var i = 0; i < scriptNodes.length; i++) {
      var sc = scriptNodes[i];
      var srcAttr = sc.getAttribute('src');
      if (srcAttr) {
        scripts.push({ src: toAbsUrl(srcAttr, target) });
      } else {
        scripts.push({ code: sc.textContent || sc.text || '' });
      }
      sc.parentNode.removeChild(sc);
    }

    // 替换标题、body 类名（用户端 / 管理端外壳）与内容
    document.title = doc.title || document.title;
    document.body.setAttribute('class', doc.body.getAttribute('class') || '');
    document.body.removeAttribute('style');
    document.body.innerHTML = doc.body.innerHTML;

    // 外壳归位：同一侧栏节点重新挂回新的 .zf-app 首位，DOM 与 jQuery 数据都不丢
    var app = document.querySelector('.zf-app');
    if (keepSidebar && app && oldSidebar) {
      app.insertBefore(oldSidebar, app.firstChild);
      if (oldScrim) { app.appendChild(oldScrim); }
    }

    // 先更新地址栏再执行脚本：脚本里读取 location.search / hash 拿到的才是目标页的值
    if (mode === 'push') {
      try { history.pushState({ zfSpa: true, scrollY: 0 }, '', target); } catch (e) { /* 忽略 */ }
    } else if (mode === 'replace') {
      try { history.replaceState({ zfSpa: true, scrollY: 0 }, '', target); } catch (e) { /* 忽略 */ }
    }
    currentURL = window.location.href;
    window.scrollTo(0, 0);

    runScripts(scripts, function () {
      if (ZF.adminProgress) { try { ZF.adminProgress.done(); } catch (e) { /* 忽略 */ } }
      if (typeof restoreScroll === 'number' && restoreScroll > 0) {
        setTimeout(function () { window.scrollTo(0, restoreScroll); }, 0);
        return;
      }
      if (window.location.hash) {
        var id = window.location.hash.substring(1);
        try { id = decodeURIComponent(id); } catch (e2) { /* 保持原样 */ }
        var el = document.getElementById(id);
        if (el && el.scrollIntoView) { el.scrollIntoView(); }
      }
    });
    return true;
  }

  /**
   * 站内无刷新切换：抓取目标页 HTML 后应用；结构不符或请求失败退回浏览器整页跳转。
   * @param {string} target 目标页绝对地址
   * @param {string} mode push | replace | pop
   * @param {number|null} restoreScroll 后退 / 前进时要恢复的滚动位置
   */
  function spaLoad(target, mode, restoreScroll) {
    var seq = ++navSeq;
    if (ZF.adminProgress) { try { ZF.adminProgress.start(); } catch (e) { /* 忽略 */ } }
    $.ajax({ url: target, type: 'GET', dataType: 'text', cache: true })
      .done(function (html) {
        if (seq !== navSeq) { return; }
        var ok = applyPage(html, target, mode, restoreScroll);
        if (!ok) { window.location.href = target; }
      })
      .fail(function () {
        if (seq !== navSeq) { return; }
        window.location.href = target;
      });
  }

  /** 是否启用无刷新切换：只有带共享外壳的内页才启用（登录页 / 根入口页不启用） */
  var spaEnabled = !!(window.history && window.history.pushState && document.querySelector('.zf-app'));

  /**
   * 点击站内链接：同源 .html 页面改为无刷新切换；
   * 登录页 / 外链 / 新窗口 / 下载 / 纯 hash 链接保持浏览器原生行为。
   * @param {jQuery.Event} e 点击事件
   */
  function onSpaClick(e) {
    if (!spaEnabled || e.isDefaultPrevented()) { return; }
    if (e.which && e.which !== 1) { return; }
    if (e.metaKey || e.ctrlKey || e.shiftKey || e.altKey) { return; }
    var a = e.currentTarget;
    if (a.target && a.target !== '_self') { return; }
    if (a.hasAttribute('download') || a.getAttribute('data-no-spa') !== null) { return; }
    var href = a.getAttribute('href') || '';
    if (!href || href.charAt(0) === '#' || /^javascript:/i.test(href) || /^mailto:/i.test(href)) { return; }
    var url;
    try { url = new URL(a.href, window.location.href); } catch (err) { return; }
    if (url.origin !== window.location.origin) { return; }
    if (url.pathname.indexOf(CTX + '/') !== 0) { return; }
    if (!/\.html$/i.test(url.pathname)) { return; }
    // 登录页与站点根入口仍整页加载
    if (url.pathname === CTX + '/login.html' || url.pathname === CTX + '/index.html') { return; }
    // 当前页：仅 hash 不同交给浏览器原生锚点跳转；完全同址则不再整页重载
    if (url.pathname === window.location.pathname && url.search === window.location.search) {
      if (url.hash === window.location.hash) { e.preventDefault(); }
      return;
    }
    e.preventDefault();
    // 记下当前滚动位置，供后退 / 前进时恢复
    try {
      history.replaceState({ zfSpa: true, scrollY: window.scrollY || 0 }, '', window.location.href);
    } catch (err2) { /* 忽略 */ }
    spaLoad(url.href, 'push', null);
  }

  /**
   * 程序化站内跳转：启用无刷新切换时走 SPA 加载，否则退回整页跳转。
   * 供按钮脚本（如问答「据此起草」）代替直接改 window.location.href。
   * @param {string} url 站内地址
   */
  ZF.go = function (url) {
    var u;
    try { u = new URL(url, window.location.href); } catch (e) { window.location.href = url; return; }
    var canSpa = spaEnabled && u.origin === window.location.origin &&
      /\.html$/i.test(u.pathname) &&
      u.pathname !== CTX + '/login.html' && u.pathname !== CTX + '/index.html';
    if (!canSpa) { window.location.href = url; return; }
    try {
      history.replaceState({ zfSpa: true, scrollY: window.scrollY || 0 }, '', window.location.href);
    } catch (e2) { /* 忽略 */ }
    spaLoad(u.href, 'push', null);
  };

  if (spaEnabled) {
    try {
      history.replaceState({ zfSpa: true, scrollY: window.scrollY || 0 }, '', window.location.href);
    } catch (e3) { /* 忽略 */ }
    $(document).on('click.zfspa', 'a[href]', onSpaClick);
    window.addEventListener('popstate', function (e) {
      var here = window.location.href;
      // 只改了 hash：浏览器已处理锚点定位，无需重新加载
      if (stripHash(here) === stripHash(currentURL)) {
        currentURL = here;
        return;
      }
      var st = e.state || {};
      var scroll = (st.zfSpa && typeof st.scrollY === 'number') ? st.scrollY : null;
      spaLoad(here, 'pop', scroll);
    });
  }

  window.ZF = ZF;
})(window, jQuery);

  /* ==================================================================
   *  自定义下拉：优化原生 <select> 的观感
   *
   *  为什么需要：原生 select 展开后的弹层由浏览器/系统渲染 ——
   *  字体、内边距、选项高亮色（那块灰色）都无法用 CSS 控制。
   *  做法：**保留原生 select** 作为「数据源 + 取值 + change 事件」，
   *  仅把它视觉隐藏，在其位置渲染一套自定义的触发器与弹层。
   *  ⇒ 页面里既有的 `$sel.val()` / `.on('change')` / `ZF.filterParams()`
   *    一律无需修改；可访问性用 aria-haspopup/expanded/selected + 键盘操作保住。
   * ================================================================== */

  /** 已增强的下拉实例（用于互斥展开与标签同步） */
  var zfSelects = [];

  /** 关闭所有已展开的下拉 */
  function zfCloseAllSelects() {
    var i;
    for (i = 0; i < zfSelects.length; i++) {
      zfSelects[i].close();
    }
  }

  /** 增强单个原生 select */
  function zfEnhanceOne(el) {
    if (!el || el.__zfEnhanced) { return; }
    el.__zfEnhanced = true;

    var $el = $(el);
    var $wrap = $('<span class="zf-selectwrap"></span>');
    var $trig = $('<button type="button" class="zf-select" aria-haspopup="listbox" aria-expanded="false">' +
      '<span class="zf-select__value"></span>' +
      '<i class="bi bi-chevron-down zf-select__arrow" aria-hidden="true"></i></button>');
    var $menu = $('<div class="zf-select__menu" role="listbox"></div>');

    $el.addClass('zf-select__native');
    $el.after($wrap);
    $wrap.append($el).append($trig).append($menu);

    var rec = { el: el, $wrap: $wrap, $trig: $trig, $menu: $menu, lastText: null, active: -1 };

    /** 当前选中项文本 */
    rec.label = function () {
      var o = el.options[el.selectedIndex];
      return o ? $.trim($(o).text()) : '';
    };

    /** 同步触发器文本 —— 页面用 `$sel.val('')` 之类的赋值也能跟上 */
    rec.sync = function () {
      var t = rec.label();
      if (t !== rec.lastText) {
        rec.lastText = t;
        $trig.find('.zf-select__value').text(t || '全部');
        $trig.toggleClass('zf-select--unset', !t);
      }
    };

    /** 按当前 options 重建弹层（选项是异步填进去的，所以每次展开时重建） */
    rec.build = function () {
      var html = '';
      var i;
      for (i = 0; i < el.options.length; i++) {
        var o = el.options[i];
        var on = (i === el.selectedIndex);
        html += '<div class="zf-select__opt' + (on ? ' zf-select__opt--on' : '') + '"' +
          ' role="option" data-index="' + i + '" aria-selected="' + (on ? 'true' : 'false') + '">' +
          ZF.escape($(o).text()) + '</div>';
      }
      $menu.html(html);
      rec.active = el.selectedIndex;
      rec.mark();
    };

    /** 标记键盘高亮项 */
    rec.mark = function () {
      var $opts = $menu.children();
      $opts.removeClass('is-active');
      var $cur = $opts.eq(rec.active);
      $cur.addClass('is-active');
      if (rec.active >= 0 && $menu[0].scrollHeight > $menu[0].clientHeight) {
        var top = $cur[0].offsetTop;
        var h = $menu[0].clientHeight;
        if (top < $menu[0].scrollTop || top + 30 > $menu[0].scrollTop + h) {
          $menu[0].scrollTop = Math.max(0, top - h / 2);
        }
      }
    };

    rec.open = function () {
      if ($wrap.hasClass('zf-selectwrap--open')) { return; }
      zfCloseAllSelects();
      rec.build();
      $wrap.addClass('zf-selectwrap--open');
      $trig.attr('aria-expanded', 'true');
    };

    rec.close = function () {
      $wrap.removeClass('zf-selectwrap--open');
      $trig.attr('aria-expanded', 'false');
    };

    rec.toggle = function () {
      if ($wrap.hasClass('zf-selectwrap--open')) { rec.close(); } else { rec.open(); }
    };

    /** 选中第 i 项并通知原生 select */
    rec.pick = function (i) {
      var o = el.options[i];
      if (!o) { return; }
      if (i !== el.selectedIndex) {
        el.selectedIndex = i;
        rec.sync();
        $el.trigger('change');
      }
      rec.close();
      $trig.trigger('focus');
    };

    $trig.on('click', function (e) {
      e.preventDefault();
      e.stopPropagation();
      rec.toggle();
    });

    $trig.on('keydown', function (e) {
      var k = e.keyCode;
      var open = $wrap.hasClass('zf-selectwrap--open');
      if (!open && (k === 13 || k === 32 || k === 40 || k === 38)) {
        e.preventDefault(); rec.open(); return;
      }
      if (!open) { return; }
      if (k === 27) { e.preventDefault(); rec.close(); return; }
      if (k === 13 || k === 32) { e.preventDefault(); rec.pick(rec.active); return; }
      if (k === 40 || k === 38) {
        e.preventDefault();
        rec.active += (k === 40 ? 1 : -1);
        if (rec.active < 0) { rec.active = el.options.length - 1; }
        if (rec.active > el.options.length - 1) { rec.active = 0; }
        rec.mark();
      }
    });

    $menu.on('mousedown', '.zf-select__opt', function (e) {
      e.preventDefault();
      rec.pick(parseInt($(this).attr('data-index'), 10));
    });

    // 原生 select 自身变化（含 JS 触发）→ 同步文本
    $el.on('change', function () { rec.sync(); });

    rec.sync();
    zfSelects.push(rec);
  }

  /**
   * 增强作用域内的原生下拉。
   * @param {jQuery|string|Element} [root] 作用域，缺省为整个文档
   */
  ZF.enhanceSelect = function (root) {
    var $scope = root ? $(root) : $(document);
    $scope.find('select.zf-form-control').each(function () { zfEnhanceOne(this); });
  };

  // 互斥展开 + 点击空白关闭
  $(document).on('mousedown.zfselect', function (e) {
    if (!$(e.target).closest('.zf-selectwrap').length) { zfCloseAllSelects(); }
  });
  $(document).on('keydown.zfselect', function (e) {
    if (e.keyCode === 27) { zfCloseAllSelects(); }
  });

  // 页面用 `$sel.val('')` 直接改值时不会触发 change，这里轻量轮询兜底同步文本
  setInterval(function () {
    var i;
    for (i = 0; i < zfSelects.length; i++) {
      if (!zfSelects[i].el || !zfSelects[i].el.parentNode) { continue; }   // 已从 DOM 移除
      zfSelects[i].sync();
    }
  }, 400);
