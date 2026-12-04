package com.deploytool.audit;

import com.deploytool.dto.Vos;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/audit")
@RequiredArgsConstructor
public class AuditController {

    private final AuditLogRepo repo;

    @GetMapping("/logs")
    public Map<String, Object> logs(@RequestParam(defaultValue = "0") int page,
                                    @RequestParam(defaultValue = "20") int size) {
        Page<AuditLog> result = repo.findAllByOrderByTimeDesc(
                PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 200)));

        List<Map<String, Object>> content = result.getContent().stream()
                .map(a -> Map.<String, Object>of(
                        "id", a.getId(),
                        "time", Vos.fmt(a.getTime()),
                        "username", a.getUsername() == null ? "" : a.getUsername(),
                        "method", a.getMethod() == null ? "" : a.getMethod(),
                        "path", a.getPath() == null ? "" : a.getPath(),
                        "status", a.getStatus() == null ? 0 : a.getStatus(),
                        "durationMs", a.getDurationMs() == null ? 0 : a.getDurationMs(),
                        "ip", a.getIp() == null ? "" : a.getIp(),
                        "outcome", a.getOutcome() == null ? "" : a.getOutcome()))
                .toList();

        return Map.of(
                "content", content,
                "totalPages", result.getTotalPages(),
                "totalElements", result.getTotalElements());
    }
}
