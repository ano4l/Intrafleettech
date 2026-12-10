package com.intrafleettech.auth;

public enum Role {
    /** Intrafleettech staff: manage clients and trackers. Belongs to no tenant. */
    PLATFORM_ADMIN,
    /** Client administrator: manages the client's users, vehicles, drivers and tags. */
    TENANT_ADMIN,
    /** Client operations staff: manages vehicles, drivers and tags. */
    DISPATCHER,
    /** Read-only client user. */
    VIEWER;

    public boolean isTenantRole() {
        return this != PLATFORM_ADMIN;
    }
}
