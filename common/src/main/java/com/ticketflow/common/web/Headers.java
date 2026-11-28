package com.ticketflow.common.web;

/**
 * Headers the API gateway sets after it validates the JWT. Downstream services trust
 * them because the gateway strips any client-supplied copies first (no spoofing), and in
 * production the services are reachable only from inside the network.
 */
public final class Headers {

    public static final String USER_ID = "X-User-Id";
    public static final String USER_ROLES = "X-User-Roles";

    private Headers() {
    }
}
