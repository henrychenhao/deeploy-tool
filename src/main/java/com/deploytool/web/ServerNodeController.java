package com.deploytool.web;

import com.deploytool.crypto.CryptoService;
import com.deploytool.dto.Vos;
import com.deploytool.entity.AppService;
import com.deploytool.entity.ServerNode;
import com.deploytool.repo.AppServiceRepo;
import com.deploytool.repo.ServerNodeRepo;
import com.deploytool.ssh.SshService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@Slf4j
@RestController
@RequestMapping("/api/servers")
@RequiredArgsConstructor
public class ServerNodeController {

    private final ServerNodeRepo serverRepo;
    private final AppServiceRepo appRepo;
    private final CryptoService crypto;
    private final SshService ssh;

    @GetMapping
    public List<Vos.ServerNodeVo> list() {
        return serverRepo.findAll().stream()
                .map(this::toVo)
                .toList();
    }

    @PostMapping
    public Vos.ServerNodeVo create(@RequestBody Vos.ServerNodeRequest req) {
        ServerNode s = new ServerNode();
        apply(req, s, true);
        s = serverRepo.save(s);
        return toVo(s);
    }

    @PutMapping("/{id}")
    public Vos.ServerNodeVo update(@PathVariable Long id, @RequestBody Vos.ServerNodeRequest req) {
        ServerNode s = serverRepo.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("服务器不存在: " + id));
        apply(req, s, false);
        s = serverRepo.save(s);
        return toVo(s);
    }

    @DeleteMapping("/{id}")
    @Transactional
    public Vos.Result delete(@PathVariable Long id) {
        if (!serverRepo.existsById(id)) {
            return Vos.Result.fail("服务器不存在");
        }
        // 级联删除该服务器下所有服务
        appRepo.findByServerIdOrderByName(id).forEach(appRepo::delete);
        serverRepo.deleteById(id);
        return Vos.Result.ok("已删除");
    }

    @PostMapping("/{id}/test")
    public Vos.Result testConnection(@PathVariable Long id) {
        ServerNode s = serverRepo.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("服务器不存在: " + id));
        try {
            String password = crypto.decrypt(s.getPasswordEnc());
            StringBuilder sb = new StringBuilder();
            ssh.testConnection(s.getHost(), s.getPort(), s.getUsername(), password, sb);
            return Vos.Result.ok("连接成功" + (sb.isEmpty() ? "" : "：" + sb));
        } catch (Exception e) {
            return Vos.Result.fail("连接失败：" + e.getMessage());
        }
    }

    private void apply(Vos.ServerNodeRequest req, ServerNode s, boolean isCreate) {
        s.setName(req.name());
        s.setHost(req.host());
        s.setPort(req.port() == null ? 22 : req.port());
        s.setUsername(req.username());
        s.setRemark(req.remark());
        if (isCreate || (req.password() != null && !req.password().isEmpty())) {
            try {
                s.setPasswordEnc(crypto.encrypt(req.password() == null ? "" : req.password()));
            } catch (Exception e) {
                throw new RuntimeException("密码加密失败: " + e.getMessage(), e);
            }
        }
        // sudo 配置
        if (req.sudoEnabled() != null) {
            s.setSudoEnabled(req.sudoEnabled());
        }
        if (isCreate || (req.sudoPassword() != null && !req.sudoPassword().isEmpty())) {
            try {
                s.setSudoPwdEnc(crypto.encrypt(req.sudoPassword() == null ? "" : req.sudoPassword()));
            } catch (Exception e) {
                throw new RuntimeException("sudo密码加密失败: " + e.getMessage(), e);
            }
        }
    }

    private Vos.ServerNodeVo toVo(ServerNode s) {
        return new Vos.ServerNodeVo(
                s.getId(), s.getName(), s.getHost(), s.getPort(), s.getUsername(),
                s.getPasswordEnc() != null && !s.getPasswordEnc().isEmpty(),
                s.getSudoEnabled(),
                s.getSudoPwdEnc() != null && !s.getSudoPwdEnc().isEmpty(),
                s.getRemark(), Vos.fmt(s.getCreateTime()), Vos.fmt(s.getUpdateTime()));
    }
}
