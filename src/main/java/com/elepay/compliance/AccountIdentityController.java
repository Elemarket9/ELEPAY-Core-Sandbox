package com.elepay.compliance;

import com.elepay.identity.Actor;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Past;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** A signed-in person checks their own identity. Nobody can check another person's card here. */
@RestController
@RequestMapping("/v1/identity")
class AccountIdentityController {
    private final AccountIdentityVerifications verifications;

    AccountIdentityController(AccountIdentityVerifications verifications) {
        this.verifications = verifications;
    }

    record GhanaCardRequest(@NotBlank @Size(max = 20) String idNumber,
                            @NotBlank @Size(max = 160) String fullName,
                            @NotNull @Past LocalDate dateOfBirth) {}

    @GetMapping
    public AccountIdentityVerifications.IdentityStatus current(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        var actor = Actor.current();
        actor.requireUser();
        return verifications.current(actor.subject());
    }

    @PostMapping("/ghana-card")
    public AccountIdentityVerifications.IdentityStatus verifyGhanaCard(@Valid @RequestBody GhanaCardRequest request,
                                                             HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        var actor = Actor.current();
        actor.requireUser();
        return verifications.verifyGhanaCard(actor.subject(), request.idNumber(), request.fullName(), request.dateOfBirth());
    }
}
