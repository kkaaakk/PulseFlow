package com.pulseflow.boot.agenttools;

import cn.dev33.satoken.stp.StpUtil;
import com.pulseflow.campaign.draft.CampaignSession;
import com.pulseflow.campaign.exception.CampaignForbiddenException;
import com.pulseflow.common.model.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.TransactionException;
import org.springframework.dao.DataAccessException;
import org.springframework.web.bind.annotation.*;

import java.io.InputStream;
import java.util.Collections;

/** Explicit admin Web sessions only. Bearer material is returned once after transaction commit. */
@RestController
@RequestMapping("/api/system/mcp-clients")
@RequiredArgsConstructor
public class McpClientController {
    private final CampaignSession session;
    private final McpClients clients;

    @ModelAttribute
    public void requireAdmin(HttpServletRequest request) {
        var actor = session.current();
        request.setAttribute(McpAudit.ADMIN, actor.id());
        var headers = Collections.list(request.getHeaders("token"));
        if (!actor.reviewer() || headers.size() != 1 || headers.get(0).isBlank()
                || !headers.get(0).equals(StpUtil.getTokenValue())
                || request.getHeader(McpClients.HEADER) != null || request.getQueryString() != null) {
            throw new CampaignForbiddenException("仅限管理员通过工作台管理客户端");
        }
        request.setAttribute(McpAudit.AUTHORIZED, true);
    }

    @GetMapping
    public ApiResponse<McpClients.Directory> list() {
        return ApiResponse.success(clients.list());
    }

    @PostMapping
    public ApiResponse<McpClients.Issued> create(@RequestAttribute(McpAudit.ADMIN) Long admin,
                                                 InputStream body, HttpServletRequest request) {
        var credential = clients.create(admin, McpController.read(body, McpClients.Settings.class));
        request.setAttribute(McpAudit.CLIENT, credential.client());
        return ApiResponse.success(credential);
    }

    @PutMapping("/{id}")
    public ApiResponse<McpClients.Client> update(@RequestAttribute(McpAudit.ADMIN) Long admin,
                                                 @PathVariable long id, InputStream body, HttpServletRequest request) {
        if (id > 0) request.setAttribute(McpAudit.TARGET, id);
        var client = clients.update(admin, id, McpController.read(body, McpClients.Settings.class));
        request.setAttribute(McpAudit.CLIENT, client);
        return ApiResponse.success(client);
    }

    @PostMapping("/{id}/rotate")
    public ApiResponse<McpClients.Issued> rotate(@RequestAttribute(McpAudit.ADMIN) Long admin,
                                                 @PathVariable long id, InputStream body, HttpServletRequest request) {
        if (id > 0) request.setAttribute(McpAudit.TARGET, id);
        var credential = clients.rotate(admin, id, McpController.read(body, McpClients.Rotation.class));
        request.setAttribute(McpAudit.CLIENT, credential.client());
        return ApiResponse.success(credential);
    }

    @ResponseStatus(HttpStatus.CONFLICT)
    @ExceptionHandler(DuplicateKeyException.class)
    public ApiResponse<Void> duplicate() {
        return ApiResponse.fail(409, "客户端名称已存在");
    }

    @ResponseStatus(HttpStatus.BAD_REQUEST)
    @ExceptionHandler(IllegalArgumentException.class)
    public ApiResponse<Void> invalid() {
        return ApiResponse.fail(400, "请检查客户端名称、运营账号、权限和有效期");
    }

    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    @ExceptionHandler({DataAccessException.class, TransactionException.class, AgentGatewayException.class})
    public ApiResponse<Void> unavailable() {
        return ApiResponse.fail(503, "客户端授权服务暂不可用");
    }
}
