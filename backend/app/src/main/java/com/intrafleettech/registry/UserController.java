package com.intrafleettech.registry;

import com.intrafleettech.api.ApiException;
import com.intrafleettech.auth.CurrentUser;
import com.intrafleettech.auth.Role;
import com.intrafleettech.config.DataSourceConfig.TenantDb;
import com.intrafleettech.tenancy.TenantContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.List;

/** Users of the current client. Client administrators only. Users are disabled, never deleted. */
@RestController
@RequestMapping("/api/v1/users")
@PreAuthorize("hasRole('TENANT_ADMIN')")
public class UserController {

    private final Users users;

    public UserController(Users users) {
        this.users = users;
    }

    public record User(long id, String email, String displayName, String role, String status,
                       OffsetDateTime lastLoginAt, OffsetDateTime createdAt) {
    }

    public record CreateUserRequest(
            @NotBlank @Email @Size(max = 200) String email,
            @NotBlank @Size(max = 100) String displayName,
            @NotBlank @Size(min = 12, max = 200) String password,
            @NotNull @Pattern(regexp = "TENANT_ADMIN|DISPATCHER|VIEWER") String role
    ) {
    }

    public record UpdateUserRequest(
            @NotBlank @Size(max = 100) String displayName,
            @NotNull @Pattern(regexp = "TENANT_ADMIN|DISPATCHER|VIEWER") String role,
            @NotNull @Pattern(regexp = "ACTIVE|DISABLED") String status,
            @Size(min = 12, max = 200) String password
    ) {
    }

    @GetMapping
    public List<User> list() {
        return users.list();
    }

    @GetMapping("/{id}")
    public User get(@PathVariable long id) {
        return users.get(id);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public User create(@Valid @RequestBody CreateUserRequest request) {
        return users.create(request);
    }

    @PutMapping("/{id}")
    public User update(@PathVariable long id, @Valid @RequestBody UpdateUserRequest request) {
        return users.update(id, request);
    }

    @Service
    @Transactional
    public static class Users {

        private static final String COLUMNS = "id, email, display_name, role, status, last_login_at, created_at";

        private final TenantDb db;
        private final PasswordEncoder passwords;

        public Users(TenantDb db, PasswordEncoder passwords) {
            this.db = db;
            this.passwords = passwords;
        }

        @Transactional(readOnly = true)
        public List<User> list() {
            return db.jdbc().sql("SELECT " + COLUMNS + " FROM app_user WHERE tenant_id = :tenant ORDER BY email")
                    .param("tenant", TenantContext.requireTenantId())
                    .query(User.class).list();
        }

        @Transactional(readOnly = true)
        public User get(long id) {
            return db.jdbc().sql("SELECT " + COLUMNS + " FROM app_user WHERE tenant_id = :tenant AND id = :id")
                    .param("tenant", TenantContext.requireTenantId()).param("id", id)
                    .query(User.class).optional().orElseThrow(() -> ApiException.notFound("User"));
        }

        /**
         * The caller must be an active administrator of the client now, not merely when their token was issued. The
         * rows of all the client's administrators are locked, so two administrators removing each other at the same
         * moment cannot both succeed and leave the client with none.
         */
        private List<Long> lockAdministrators(long tenant) {
            List<Long> administrators = db.jdbc().sql("""
                            SELECT id FROM app_user
                            WHERE tenant_id = :tenant AND role = 'TENANT_ADMIN' AND status = 'ACTIVE'
                            ORDER BY id FOR UPDATE""")
                    .param("tenant", tenant).query(Long.class).list();
            if (!administrators.contains(CurrentUser.get().userId())) {
                throw ApiException.unauthorized("Your administrator access has ended; log in again");
            }
            return administrators;
        }

        public User create(CreateUserRequest request) {
            lockAdministrators(TenantContext.requireTenantId());
            long id = db.jdbc().sql("""
                            INSERT INTO app_user (tenant_id, email, display_name, password_hash, role)
                            VALUES (:tenant, :email, :name, :hash, :role) RETURNING id""")
                    .param("tenant", TenantContext.requireTenantId())
                    .param("email", request.email().trim())
                    .param("name", request.displayName().trim())
                    .param("hash", passwords.encode(request.password()))
                    .param("role", Role.valueOf(request.role()).name())
                    .query(Long.class).single();
            return get(id);
        }

        public User update(long id, UpdateUserRequest request) {
            long tenant = TenantContext.requireTenantId();
            // Hash before taking locks: it is slow.
            String hash = request.password() == null ? null : passwords.encode(request.password());
            lockAdministrators(tenant);
            User existing = get(id);
            if (existing.id() == CurrentUser.get().userId()
                    && (!"TENANT_ADMIN".equals(request.role()) || !"ACTIVE".equals(request.status()))) {
                throw ApiException.conflict("You cannot remove your own administrator access");
            }
            // A new password, role or status ends the user's sessions (token_version); a new password or a return to
            // ACTIVE also lifts a lock from failed logins.
            boolean access = hash != null || !existing.role().equals(request.role()) || !existing.status().equals(request.status());
            boolean unlock = hash != null || (!"ACTIVE".equals(existing.status()) && "ACTIVE".equals(request.status()));
            db.jdbc().sql("""
                            UPDATE app_user SET display_name = :name, role = :role, status = :status,
                                   password_hash = COALESCE(:hash, password_hash),
                                   token_version = token_version + :bump,
                                   failed_logins = CASE WHEN :unlock THEN 0 ELSE failed_logins END,
                                   failed_since = CASE WHEN :unlock THEN NULL ELSE failed_since END,
                                   locked_until = CASE WHEN :unlock THEN NULL ELSE locked_until END
                            WHERE tenant_id = :tenant AND id = :id""")
                    .param("name", request.displayName().trim())
                    .param("role", request.role())
                    .param("status", request.status())
                    .param("hash", hash)
                    .param("bump", access ? 1 : 0)
                    .param("unlock", unlock)
                    .param("tenant", tenant)
                    .param("id", id)
                    .update();
            return get(id);
        }
    }
}
