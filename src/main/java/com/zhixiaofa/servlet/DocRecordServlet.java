package com.zhixiaofa.servlet;

import com.zhixiaofa.common.PageResult;
import com.zhixiaofa.common.Result;
import com.zhixiaofa.common.ResultCode;
import com.zhixiaofa.exception.BizException;
import com.zhixiaofa.model.DocRecord;
import com.zhixiaofa.model.SysUser;
import com.zhixiaofa.service.ServiceFactory;
import com.zhixiaofa.util.DocExportUtil;
import com.zhixiaofa.util.RequestUtil;
import com.zhixiaofa.util.StringUtil;

import javax.servlet.ServletOutputStream;
import javax.servlet.annotation.WebServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.net.URLEncoder;
import java.util.List;
import java.util.Map;

/**
 * 用户文书接口。映射：{@code /api/doc-records/*}
 *
 * @author 职小法小组
 * @version 1.0
 */
@WebServlet("/api/doc-records/*")
public class DocRecordServlet extends BaseServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected Result<?> handle(HttpServletRequest req, HttpServletResponse resp) throws Exception {
        String method = req.getMethod();
        String[] segs = pathSegments(req);
        com.zhixiaofa.service.DocService service = ServiceFactory.doc();

        if (segs.length == 0) {
            if ("POST".equals(method)) {
                SysUser user = requireLogin(req);
                Map<String, Object> raw = bodyMap(req);
                Long templateId = toLong(raw.get("templateId"));
                if (templateId == null) {
                    templateId = RequestUtil.getLong(req, "templateId");
                }
                if (templateId == null) {
                    throw new BizException(ResultCode.PARAM_ERROR, "templateId 不能为空");
                }
                Map<String, String> params = new java.util.LinkedHashMap<>();
                Object p = raw.get("params");
                if (p instanceof Map) {
                    for (Map.Entry<?, ?> e : ((Map<?, ?>) p).entrySet()) {
                        params.put(String.valueOf(e.getKey()),
                                e.getValue() == null ? null : String.valueOf(e.getValue()));
                    }
                }
                // 「留空字段交给 AI 补全」开关：显式传 false 则不补全；未传（旧客户端）时按后台配置处理
                Object aiRaw = raw.get("aiFill");
                boolean aiFill = aiRaw == null || parseFlag(aiRaw);
                return Result.success("文书已生成", service.generate(user.getId(), templateId, params, aiFill));
            }
            if ("GET".equals(method)) {
                requireAdmin(req);
                return Result.success(service.page(
                        RequestUtil.getString(req, "keyword"), RequestUtil.getLong(req, "userId"),
                        RequestUtil.getPageNum(req), RequestUtil.getPageSize(req)));
            }
            throw new BizException(ResultCode.METHOD_NOT_ALLOWED, "不支持的请求方法: " + method);
        }

        // 「对话式 AI 起草」解析：识别模板 + 抽字段（模型不可用返回 null，前端自动降级本地规则）
        if ("ai-parse".equals(segs[0]) && "POST".equals(method)) {
            requireLogin(req);
            Map<String, Object> raw = bodyMap(req);
            String text = raw.get("text") == null ? "" : String.valueOf(raw.get("text"));
            Long templateId = toLong(raw.get("templateId"));
            Map<String, String> known = new java.util.LinkedHashMap<>();
            Object k = raw.get("known");
            if (k instanceof Map) {
                for (Map.Entry<?, ?> e : ((Map<?, ?>) k).entrySet()) {
                    known.put(String.valueOf(e.getKey()),
                            e.getValue() == null ? null : String.valueOf(e.getValue()));
                }
            }
            return Result.success(service.aiParse(text, templateId, known));
        }

        // 「一句话起草」：从用户口述中抽取当前模板需要的字段（只读，不写库）
        if ("prefill".equals(segs[0]) && "POST".equals(method)) {
            requireLogin(req);
            Map<String, Object> raw = bodyMap(req);
            Long templateId = toLong(raw.get("templateId"));
            if (templateId == null) {
                throw new BizException(ResultCode.PARAM_ERROR, "templateId 不能为空");
            }
            Map<String, String> known = new java.util.LinkedHashMap<>();
            Object k = raw.get("known");
            if (k instanceof Map) {
                for (Map.Entry<?, ?> e : ((Map<?, ?>) k).entrySet()) {
                    known.put(String.valueOf(e.getKey()),
                            e.getValue() == null ? null : String.valueOf(e.getValue()));
                }
            }
            String text = raw.get("text") == null ? "" : String.valueOf(raw.get("text"));
            return Result.success(service.prefillByAi(templateId, known, text));
        }

        if ("mine".equals(segs[0]) && "GET".equals(method)) {
            SysUser user = requireLogin(req);
            return Result.success(service.myPage(user.getId(),
                    RequestUtil.getPageNum(req), RequestUtil.getPageSize(req)));
        }

        // 导出文件：/api/doc-records/{id}/export?format=docx|txt（直接写二进制响应，不包 JSON）
        if (segs.length == 2 && "export".equals(segs[1]) && "GET".equals(method)) {
            export(segs[0], req, resp, service);
            return null;
        }

        Long id = segmentAsLong(req, 0);
        if ("GET".equals(method)) {
            SysUser user = requireLogin(req);
            return Result.success(service.detail(id, user.getId(), "ADMIN".equalsIgnoreCase(user.getRole())));
        }
        if ("PUT".equals(method)) {
            SysUser user = requireLogin(req);
            return Result.success("已保存", service.updateContent(id, user.getId(),
                    RequestUtil.getString(req, "title"), RequestUtil.getString(req, "content")));
        }
        if ("DELETE".equals(method)) {
            SysUser user = requireLogin(req);
            service.delete(id, user.getId(), "ADMIN".equalsIgnoreCase(user.getRole()));
            return Result.success("删除成功", null);
        }
        throw new BizException(ResultCode.METHOD_NOT_ALLOWED, "不支持的请求方法: " + method);
    }

    /**
     * 导出文书为可下载文件。
     *
     * <p>权限复用 {@link com.zhixiaofa.service.DocService#detail}：本人或管理员；
     * 未登录/无权时由 BaseServlet 统一异常转成 JSON 错误（前端直接下载时表现为错误响应）。</p>
     *
     * @param idSeg 路径中的文书 id
     * @param req   请求（format 省略或 docx=Word，txt=纯文本）
     * @param resp  响应（写 Content-Disposition 附件头 + 二进制体）
     * @param service 文书业务
     */
    private void export(String idSeg, HttpServletRequest req, HttpServletResponse resp,
                        com.zhixiaofa.service.DocService service) throws IOException {
        SysUser user = requireLogin(req);
        Long id;
        try {
            id = Long.parseLong(idSeg);
        } catch (NumberFormatException e) {
            throw new BizException(ResultCode.PARAM_ERROR, "文书 id 不是合法数字");
        }
        DocRecord doc = service.detail(id, user.getId(), "ADMIN".equalsIgnoreCase(user.getRole()));

        String format = RequestUtil.getString(req, "format");
        boolean txt = "txt".equalsIgnoreCase(format);
        if (StringUtil.isNotEmpty(format) && !txt && !"docx".equalsIgnoreCase(format)) {
            throw new BizException(ResultCode.PARAM_ERROR, "仅支持导出 docx 或 txt 格式");
        }

        byte[] bytes = txt
                ? DocExportUtil.toTxt(doc.getTitle(), doc.getTemplateName(), doc.getContent())
                : DocExportUtil.toDocx(doc.getTitle(), doc.getTemplateName(), doc.getContent());
        String ext = txt ? "txt" : "docx";
        String fileName = DocExportUtil.safeFileName(doc.getTitle(), ext);
        // 中文文件名按 RFC 5987 编码；filename 给旧客户端一个 ASCII 兜底名
        String encoded = URLEncoder.encode(fileName, "UTF-8").replace("+", "%20");

        resp.setStatus(HttpServletResponse.SC_OK);
        resp.setContentType(txt ? "text/plain;charset=UTF-8"
                : "application/vnd.openxmlformats-officedocument.wordprocessingml.document");
        resp.setHeader("Content-Disposition",
                "attachment; filename=\"document." + ext + "\"; filename*=UTF-8''" + encoded);
        resp.setHeader("Cache-Control", "no-store");
        resp.setContentLength(bytes.length);
        try (ServletOutputStream out = resp.getOutputStream()) {
            out.write(bytes);
            out.flush();
        }
    }

    private Long toLong(Object v) {
        if (v == null) {
            return null;
        }
        try {
            return Long.valueOf(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            throw new BizException(ResultCode.PARAM_ERROR, "templateId 必须是数字");
        }
    }

    /** 宽松解析布尔开关：true / 1 / yes 视为开启，其余（false / 0 / no / 空串）视为关闭 */
    private static boolean parseFlag(Object v) {
        if (v instanceof Boolean) {
            return (Boolean) v;
        }
        String s = String.valueOf(v).trim();
        return "true".equalsIgnoreCase(s) || "1".equals(s) || "yes".equalsIgnoreCase(s);
    }
}
