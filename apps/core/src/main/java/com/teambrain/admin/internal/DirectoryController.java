package com.teambrain.admin.internal;

import com.teambrain.audit.AuditLog;
import com.teambrain.identity.DirectoryImport;
import com.teambrain.identity.DirectoryImport.Directory;
import com.teambrain.identity.DirectoryImport.Person;
import com.teambrain.identity.Tenant;
import com.teambrain.identity.Tenants;
import com.teambrain.permissions.CurrentUsers;
import com.teambrain.permissions.CurrentUsers.CurrentUser;
import com.teambrain.platform.ApiPaths;
import com.teambrain.shared.Traces;
import io.micrometer.core.instrument.MeterRegistry;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * A workspace administrator loads their company directory (people and teams), as JSON or as a CSV
 * export from an HR system or Google Workspace. Always the workspace in the caller's token.
 */
@RestController
@RequestMapping(ApiPaths.V1 + "/workspace/directory")
@Tag(name = "Workspace administration")
class DirectoryController {

    /** A CSV body over this many characters is refused before parsing (about 50,000 rows). */
    static final int MAX_CSV_CHARS = 10_000_000;

    private final CurrentUsers currentUsers;
    private final Tenants tenants;
    private final DirectoryImport directoryImport;
    private final AuditLog audit;
    private final MeterRegistry meters;
    private final Traces traces;

    DirectoryController(CurrentUsers currentUsers, Tenants tenants, DirectoryImport directoryImport, AuditLog audit,
            MeterRegistry meters, Traces traces) {
        this.meters = meters;
        this.traces = traces;
        this.currentUsers = currentUsers;
        this.tenants = tenants;
        this.directoryImport = directoryImport;
        this.audit = audit;
    }

    private record Admin(CurrentUser user, Tenant tenant) {
    }

    private Admin admin(Authentication auth) {
        var user = currentUsers.resolve(auth)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, "no TeamBrain user for this token"));
        if (!CurrentUsers.isWorkspaceAdmin(auth)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "workspace administrators only");
        }
        return new Admin(user, tenants.findBySlug(user.tenantSlug()).orElseThrow());
    }

    @PostMapping(consumes = "application/json")
    @Operation(summary = "Import the company directory (people with their teams, and teams with their parent team)")
    DirectoryImport.Result importJson(Authentication auth, @RequestBody Directory directory) {
        return run(admin(auth), directory);
    }

    @PostMapping(consumes = {"text/csv", "text/plain"})
    @Operation(summary = "Import the company directory from CSV: a header row with email, name, title and teams "
            + "(teams separated by ';'). Only email is required.")
    DirectoryImport.Result importCsv(Authentication auth, @RequestBody String csv,
            @RequestParam(defaultValue = "false") boolean disableMissing) {
        var admin = admin(auth);
        if (csv.length() > MAX_CSV_CHARS) {
            throw new DirectoryImport.InvalidDirectory("the CSV is larger than " + MAX_CSV_CHARS + " characters");
        }
        return run(admin, new Directory(parseCsv(csv), List.of(), disableMissing));
    }

    private DirectoryImport.Result run(Admin admin, Directory directory) {
        DirectoryImport.Result result;
        try (var step = traces.step("directory import").tag("directory.people", directory.people().size())) {
            result = directoryImport.importDirectory(admin.tenant().id(), directory, admin.user().ref().userId());
            step.tag("directory.created", result.created()).tag("directory.disabled", result.disabled());
        }
        meters.counter("teambrain.directory.imports").increment();
        meters.counter("teambrain.directory.people", "change", "created").increment(result.created());
        meters.counter("teambrain.directory.people", "change", "disabled").increment(result.disabled());
        audit.record(admin.tenant().id(), "user:" + admin.user().ref().userId(), "directory.imported", "tenant",
                admin.tenant().id().toString(), Map.of("people", result.people(), "created", result.created(),
                        "membershipsAdded", result.membershipsAdded(), "membershipsRemoved",
                        result.membershipsRemoved(), "disabled", result.disabled()));
        return result;
    }

    @ExceptionHandler(DirectoryImport.InvalidDirectory.class)
    ProblemDetail invalid(DirectoryImport.InvalidDirectory e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    /** RFC 4180 CSV: a header row naming the columns (any order, case-insensitive), quoted fields allowed. */
    static List<Person> parseCsv(String csv) {
        var rows = rows(csv.startsWith("﻿") ? csv.substring(1) : csv);
        if (rows.isEmpty()) {
            throw new DirectoryImport.InvalidDirectory("the CSV is empty");
        }
        var header = rows.getFirst().stream().map(h -> h.strip().toLowerCase(Locale.ROOT)).toList();
        int email = column(header, "email", "e-mail", "primary email", "mail");
        if (email < 0) {
            throw new DirectoryImport.InvalidDirectory("the CSV needs an 'email' column");
        }
        int name = column(header, "name", "display name", "full name");
        int first = column(header, "first name", "given name");
        int last = column(header, "last name", "family name", "surname");
        int title = column(header, "title", "job title");
        int teams = column(header, "teams", "groups", "team", "department");
        var people = new ArrayList<Person>();
        for (var row : rows.subList(1, rows.size())) {
            if (row.stream().allMatch(String::isBlank)) {
                continue;
            }
            String n = cell(row, name);
            if (n == null && (first >= 0 || last >= 0)) {
                n = java.util.stream.Stream.of(cell(row, first), cell(row, last)).filter(java.util.Objects::nonNull)
                        .collect(java.util.stream.Collectors.joining(" "));
            }
            String t = cell(row, teams);
            people.add(new Person(cell(row, email), n, cell(row, title),
                    t == null ? List.of() : Arrays.stream(t.split("[;|]")).map(String::strip)
                            .filter(s -> !s.isEmpty()).toList()));
        }
        return people;
    }

    private static int column(List<String> header, String... names) {
        for (String n : names) {
            int i = header.indexOf(n);
            if (i >= 0) {
                return i;
            }
        }
        return -1;
    }

    private static String cell(List<String> row, int i) {
        if (i < 0 || i >= row.size()) {
            return null;
        }
        String v = row.get(i).strip();
        return v.isEmpty() ? null : v;
    }

    private static List<List<String>> rows(String csv) {
        var rows = new ArrayList<List<String>>();
        var row = new ArrayList<String>();
        var field = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < csv.length(); i++) {
            char c = csv.charAt(i);
            if (quoted) {
                if (c == '"' && i + 1 < csv.length() && csv.charAt(i + 1) == '"') {
                    field.append('"');
                    i++;
                } else if (c == '"') {
                    quoted = false;
                } else {
                    field.append(c);
                }
            } else if (c == '"' && field.isEmpty()) {
                quoted = true;
            } else if (c == ',') {
                row.add(field.toString());
                field.setLength(0);
            } else if (c == '\n' || c == '\r') {
                if (c == '\r' && i + 1 < csv.length() && csv.charAt(i + 1) == '\n') {
                    i++;
                }
                row.add(field.toString());
                field.setLength(0);
                rows.add(row);
                row = new ArrayList<>();
            } else {
                field.append(c);
            }
        }
        if (!field.isEmpty() || !row.isEmpty()) {
            row.add(field.toString());
            rows.add(row);
        }
        return rows;
    }
}
