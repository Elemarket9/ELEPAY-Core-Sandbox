package com.elepay.merchanttools.restaurant;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Unauthenticated by design: the pairing code is the credential. Rate limited with other public endpoints. */
@RestController
@RequestMapping("/v1/public/kitchen")
public class KitchenPairingController {
    private final KitchenDeviceService devices;

    private com.elepay.common.Audit audit;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAudit(com.elepay.common.Audit audit) {
        this.audit = audit;
    }

    public KitchenPairingController(KitchenDeviceService devices) {
        this.devices = devices;
    }

    public record PairRequest(String merchantCode, String code, String deviceName) {}

    @PostMapping("/pair")
    public KitchenDeviceService.Paired pair(@RequestBody PairRequest req) {
        var paired = devices.pair(req.merchantCode(), req.code(), req.deviceName());
        if (audit != null) {
            var details = new java.util.HashMap<String, Object>();
            details.put("merchantId", paired.merchantId());
            details.put("stationId", paired.stationId());
            details.put("deviceName", req.deviceName());
            audit.record("kitchen-pairing", "restaurant.kitchen_device_paired", "api_credential:" + paired.deviceId(), details);
        }
        return paired;
    }
}
