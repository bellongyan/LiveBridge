package io.livebridge.api;

import io.livebridge.api.dto.CastRequest;
import io.livebridge.api.error.ApiException;
import io.livebridge.dlna.DeviceView;
import io.livebridge.dlna.DlnaService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * DLNA 投屏接口：设备发现 + 连线推送。
 *
 * <p>扫描与推送都会发起阻塞的网络 IO（组播收包、SOAP 请求），
 * 统一丢到虚拟线程上执行，WebFlux 的事件循环只负责编排。
 */
@RestController
@RequestMapping("/api/dlna")
public class DlnaController {

    private final DlnaService dlnaService;
    private final Scheduler virtualThreadScheduler;

    public DlnaController(DlnaService dlnaService, Scheduler virtualThreadScheduler) {
        this.dlnaService = dlnaService;
        this.virtualThreadScheduler = virtualThreadScheduler;
    }

    /** 设备列表（带投屏状态），页面轮询用。 */
    @GetMapping("/devices")
    public List<DeviceView> devices() {
        return dlnaService.devices();
    }

    /** 主动扫描局域网 DLNA 设备（约 3 秒）。 */
    @PostMapping("/scan")
    public Mono<DlnaService.ScanResult> scan() {
        return Mono.fromCallable(dlnaService::scan).subscribeOn(virtualThreadScheduler);
    }

    /** 建立连线：把流推送到设备。 */
    @PostMapping("/cast")
    public Mono<DeviceView> cast(@Valid @RequestBody CastRequest request) {
        return Mono.fromCallable(() -> dlnaService.cast(
                        request.udn(), request.streamKey(), request.format(), request.host()))
                .subscribeOn(virtualThreadScheduler);
    }

    /** 断线：停止设备播放。 */
    @PostMapping("/stop")
    public Mono<Map<String, Object>> stop(@RequestBody(required = false) Map<String, String> body) {
        String udn = body == null ? null : body.get("udn");
        if (udn == null || udn.isBlank()) {
            throw ApiException.badRequest("INVALID_ARGUMENT", "udn 不能为空");
        }
        return Mono.fromCallable(() -> {
            dlnaService.stop(udn);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("stopped", true);
            result.put("udn", udn);
            return result;
        }).subscribeOn(virtualThreadScheduler);
    }

    /** 基础信息：本机可选局域网地址、HTTP 端口。 */
    @GetMapping("/info")
    public DlnaService.Info info() {
        return dlnaService.info();
    }
}
