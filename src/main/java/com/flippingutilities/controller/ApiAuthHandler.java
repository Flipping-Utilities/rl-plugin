package com.flippingutilities.controller;

import com.flippingutilities.utilities.Jwt;
import com.flippingutilities.v2.settings.ProfileOptions;
import com.flippingutilities.utilities.OsrsAccount;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * This class handles all of the extra logic associated with performing logins.
 * ALL attempts to login with the api MUST go through this class.
 * Its main responsibility is ensuring that there is a central place where  components can subscribe to successful
 * logins and fire off some action whenever a login happens.
 */
@Slf4j
public class ApiAuthHandler {
    FlippingPlugin plugin;
    @Getter
    @Setter
    private boolean hasValidJWT;
    private Set<String> successfullyRegisteredRsns = new HashSet<>();
    List<Runnable> validJwtSubscriberActions = new ArrayList<>();
    List<Consumer<Boolean>> errorsSubscribers = new ArrayList<>();

    public ApiAuthHandler(FlippingPlugin plugin) {
        this.plugin = plugin;
    }

    public void subscribeToLogin(Runnable r) {
        this.validJwtSubscriberActions.add(r);
    }

    public void subscribeToError(Consumer<Boolean> consumer) {
        this.errorsSubscribers.add(consumer);
    }

    /** The stored token, or null (signed out, or the profile options aren't read yet). */
    String jwt() {
        ProfileOptions options = plugin.getProfileOptions();
        return options == null ? null : options.get(ProfileOptions.JWT, String.class);
    }

    private void setJwt(String jwt) {
        ProfileOptions options = plugin.getProfileOptions();
        if (options != null) {
            options.put(ProfileOptions.JWT, jwt);
        }
    }

    public void signOut() {
        setJwt(null);
        hasValidJWT = false;
    }

    /**
     * Shouldn't bother sending requests to the api if the jwt is not valid or the rsn was not successfully registered.
     * This is purely to prevent the plugin from sending unnecessary requests, the api would reject the requests anyway.
     */
    public boolean canCommunicateWithApi(String displayName) {
        return this.hasValidJWT && successfullyRegisteredRsns.contains(displayName);
    }

    /**
     * Validates the stored session against the api so that problems with it surface in the login panel.
     */
    public void checkApiSession() {
        if (!hasValidJWT) {
            return;
        }
        plugin.getApiRequestHandler().getUser().whenComplete((user, exception) -> {
            if (exception != null) {
                log.warn("failed to validate session, error: ", exception);
                errorsSubscribers.forEach(c -> c.accept(true));
            }
        });
    }

    /**
     * Checks if the existing JWT has expired, and if so, gets a refreshed JWT. The setting of validJwt is purely
     * to stop the plugin from making useless requests, the api will safely reject invalid jwts itself.
     * <p>
     * This should be called on client start up
     */
    public CompletableFuture<String> checkExistingJwt() {
        String jwtString = jwt();
        if (jwtString == null) {
            log.debug("no jwt stored locally, not attempting to check existing jwt");
            return CompletableFuture.completedFuture("no jwt");
        }
        try {
            Jwt jwt = Jwt.fromString(jwtString, plugin.gson);
            if (jwt.isExpired()) {
                //TODO display a message about having to relog using a new token from flopper
                log.debug("jwt is expired, prompting user to re log");
                hasValidJWT = false;
                return CompletableFuture.completedFuture("expired");
            } else if (jwt.shouldRefresh()) {
                return refreshJwt(jwtString);
            } else {
                log.debug("jwt is valid");
                hasValidJWT = true;
                validJwtSubscriberActions.forEach(Runnable::run);
                return CompletableFuture.completedFuture("valid jwt");
            }
        }
        //this catch clause is just for the Jwt.fromString line
        catch (Exception e) {
            log.warn("failed to check existing jwt, error: ", e);
            return CompletableFuture.completedFuture("error");
        }
    }

    private CompletableFuture<String> refreshJwt(String jwtString) {
        log.debug("refresh jwt");
        hasValidJWT = true; //so it passes the check in refreshJwt
        CompletableFuture<String> newJwtFuture = plugin.getApiRequestHandler().refreshJwt(jwtString);
        return newJwtFuture.whenComplete((newJwt, exception) -> {
            if (exception != null) {
                log.warn("failed to refresh jwt, error: ", exception);
                hasValidJWT = false; //validJwt is false by default, just setting it here for clarity
            } else {
                setJwt(newJwt);
                hasValidJWT = true;
                log.debug("successfully refreshed jwt");
                validJwtSubscriberActions.forEach(Runnable::run);
            }
        });
    }

    public CompletableFuture<Set<String>> checkRsn(String displayName) {
        if (!hasValidJWT) {
            log.debug("not checking rsn as we don't have a valid jwt yet");
            return CompletableFuture.completedFuture(this.successfullyRegisteredRsns);
        }
        CompletableFuture<List<OsrsAccount>> userAccountsFuture = plugin.getApiRequestHandler().getUserAccounts();
        return userAccountsFuture.thenCompose(accs -> {
            Set<String> registeredRsns = accs.stream().map(OsrsAccount::getRsn).collect(Collectors.toSet());
            if (registeredRsns.contains(displayName)) {
                successfullyRegisteredRsns.add(displayName);
                log.debug("rsn: {} is already registered, not registering again", displayName);
                return CompletableFuture.completedFuture(successfullyRegisteredRsns);
            } else {
                return plugin.getApiRequestHandler().registerNewAccount(displayName).
                        thenApply(acc -> {
                            successfullyRegisteredRsns.add(acc.getRsn());
                            log.debug("added rsn: {} to successfullyRegisteredRsns", acc.getRsn());
                            return successfullyRegisteredRsns;
                        }).
                        exceptionally(e -> {
                            log.debug("could not register display name: {}, error: {}", displayName, e);
                            return successfullyRegisteredRsns;
                        });
            }
        }).exceptionally(e -> {
            log.debug("could not check rsn", e);
            return successfullyRegisteredRsns;
        });
    }

    public CompletableFuture<String> loginWithToken(String token) {
        log.debug("attempting to login with token!");
        CompletableFuture<String> jwtFuture = plugin.getApiRequestHandler().loginWithToken(token);

        jwtFuture.whenComplete((jwt, exception) -> {
            if (exception != null) {
                log.warn("failed to login with token!", exception);
            } else {
                setJwt(jwt);
                hasValidJWT = true;
                validJwtSubscriberActions.forEach(Runnable::run);
                log.debug("successfully logged in with token!");
                if (plugin.getCurrentlyLoggedInAccount() != null) {
                    checkRsn(plugin.getCurrentlyLoggedInAccount());
                }
                checkApiSession();
            }
        });

        return jwtFuture;
    }
}
