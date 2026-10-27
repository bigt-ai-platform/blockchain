package net.bigtangle.notify;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Subscription management API. Deliberately exposed on {@code /notify/*}
 * (two path segments) by a standalone worker, not through the chain's
 * {@code /{reqCmd}} dispatcher: no new {@code ReqCmd} enum value and no widening
 * of the consensus RPC surface.
 *
 * <p>Only active when {@code notify.enabled=true}. The chain servers leave it
 * off; the worker enables it.
 */
@RestController
@RequestMapping("/notify")
@ConditionalOnProperty(name = "notify.enabled", havingValue = "true")
public class NotificationController {

    private static final Logger log = LoggerFactory.getLogger(NotificationController.class);

    private final NotificationRegistrationService registrations;
    private final FinalityOracle finality;
    private final NotifyProperties props;

    public NotificationController(NotificationRegistrationService registrations, FinalityOracle finality,
            NotifyProperties props) {
        this.registrations = registrations;
        this.finality = finality;
        this.props = props;
    }

    @PostMapping("/register")
    public ResponseEntity<Map<String, Object>> register(@RequestBody Map<String, Object> body,
            HttpServletRequest request) {
        try {
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .body(registrations.register(body, request.getRemoteAddr()));
        } catch (NotificationException e) {
            return error(e);
        } catch (Exception e) {
            log.warn("notify register error: {}", e.toString());
            return ResponseEntity.internalServerError().body(Map.of("error", "registration failed"));
        }
    }

    @PostMapping("/list")
    public ResponseEntity<?> list(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        try {
            List<Map<String, Object>> items = registrations.list(body, request.getRemoteAddr());
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .body(Map.of("subscriptions", items));
        } catch (NotificationException e) {
            return error(e);
        } catch (Exception e) {
            log.warn("notify list error: {}", e.toString());
            return ResponseEntity.internalServerError().body(Map.of("error", "list failed"));
        }
    }

    @PostMapping("/delete")
    public ResponseEntity<Map<String, Object>> delete(@RequestBody Map<String, Object> body,
            HttpServletRequest request) {
        try {
            registrations.delete(body, request.getRemoteAddr());
            return ResponseEntity.ok(Map.of("deleted", true));
        } catch (NotificationException e) {
            return error(e);
        } catch (Exception e) {
            log.warn("notify delete error: {}", e.toString());
            return ResponseEntity.internalServerError().body(Map.of("error", "delete failed"));
        }
    }

    /** Minimal public diagnostics: chain + observed finality. No subscription data. */
    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> status() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("chain", props.getChain());
        body.put("enabled", props.isEnabled());
        body.put("finality", finality.describe());
        return ResponseEntity.ok(body);
    }

    private ResponseEntity<Map<String, Object>> error(NotificationException e) {
        return ResponseEntity.status(e.getStatus()).body(Map.of("error", e.getMessage()));
    }
}
