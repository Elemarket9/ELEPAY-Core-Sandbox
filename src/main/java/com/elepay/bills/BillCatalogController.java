package com.elepay.bills;

import com.elepay.identity.Actor;
import java.util.List;
import org.springframework.web.bind.annotation.*;

/**
 * Read-only list of billers and their products. Paying bills and buying airtime need a connected carrier or
 * biller that confirms delivery. Until one is connected those purchases are refused, so keep the main-admin
 * {@code bill-payments} switch off in production.
 */
@RestController
@RequestMapping("/v1/bills/catalog")
class BillCatalogController {
    private final BillCatalogService catalog;

    BillCatalogController(BillCatalogService catalog) {
        this.catalog = catalog;
    }

    @GetMapping("/providers")
    public List<BillCatalogService.BillProvider> listBillProviders() {
        Actor.current().requireUser();
        return catalog.listActiveProviders();
    }

    @GetMapping("/providers/{providerCode}/products")
    public List<BillCatalogService.BillProduct> listBillProducts(@PathVariable String providerCode) {
        Actor.current().requireUser();
        if (providerCode == null || !providerCode.matches("[A-Za-z0-9_-]{1,40}")) {
            throw com.elepay.common.ApiException.badRequest("invalid_provider", "Unknown biller");
        }
        return catalog.listProductsForProvider(providerCode);
    }
}
