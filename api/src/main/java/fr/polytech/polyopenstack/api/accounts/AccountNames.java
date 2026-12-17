package fr.polytech.polyopenstack.api.accounts;

import fr.polytech.polyopenstack.api.ApiConfig;
import fr.polytech.polyopenstack.api.auth.CredentialStore;
import fr.polytech.polyopenstack.api.auth.CredentialStore.Credential;
import fr.polytech.polyopenstack.api.error.ApiException;
import fr.polytech.polyopenstack.model.PolyOpenStack;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;

/** Rules on account names and passwords enforced by the API. */
@ApplicationScoped
public class AccountNames {

    @Inject
    ApiConfig config;

    @Inject
    CredentialStore credentials;

    public void requireValidName(String name) {
        if (name == null || !name.matches(PolyOpenStack.USERNAME_PATTERN)) {
            throw ApiException.invalid("name", "Nom de compte invalide : 2 à 31 caractères, lettres minuscules, "
                    + "chiffres et '-', commençant par une lettre et ne finissant pas par '-'.");
        }
    }

    public void requireValidPassword(String password) {
        int min = config.accounts().minPasswordLength();
        if (password == null || password.length() < min || password.length() > 128) {
            throw ApiException.invalid("password", "Le mot de passe doit faire entre " + min + " et 128 caractères.");
        }
    }

    /**
     * Refuses a name deleted less than {@code name-reuse-delay} ago (docs/adr/0006): its x509
     * certificates may still be valid and would grant the new account's rights to the old holder.
     * A live password row without PolyUser (account deleted with kubectl) counts as just deleted.
     * An expired tombstone is released.
     */
    public void requireReusable(String name) {
        Optional<Credential> existing = credentials.find(name);
        if (existing.isEmpty()) {
            return;
        }
        Credential c = existing.get();
        if (c.live()) {
            credentials.tombstone(name);
            throw recentlyDeleted(name);
        }
        Instant cutoff = Instant.now().minus(config.accounts().nameReuseDelay());
        if (!credentials.releaseTombstone(name, cutoff)) {
            throw recentlyDeleted(name);
        }
    }

    public ApiException recentlyDeleted(String name) {
        return new ApiException(409, "NAME_RECENTLY_DELETED", "Le nom « " + name + " » appartenait à un compte "
                + "supprimé il y a moins de " + config.accounts().nameReuseDelay().toDays() + " jours : ses "
                + "certificats peuvent encore être valides, choisissez un autre nom.", Map.of("name", name));
    }
}
