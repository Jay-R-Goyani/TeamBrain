package com.teambrain.permissions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.teambrain.audit.AuditLog;
import com.teambrain.identity.IdentitySnapshot;
import com.teambrain.identity.SourceIdentityBatch;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Identity mapping as it affects access: who ends up with a source account's documents. */
class IdentityAccessTests extends PermissionTestSupport {

    @Autowired
    AuditLog audit;

    static SourceIdentityBatch account(String id, String email, boolean verified, boolean active) {
        return new SourceIdentityBatch(List.of(new SourceIdentityBatch.User(id, email, verified, id, active, Map.of())),
                List.of(), List.of());
    }

    @Test
    void verifiedEmailMapsAndGivesTheAccountsDocuments() {
        var t = fixtures().tenant("ia");
        t.user("lea");
        t.sync();
        UUID doc = t.doc("d1", t.i("jira", "A1"));
        assertThat(canRead(t.ref("lea"), doc)).isFalse();
        t.source("jira", account("A1", "lea@x.test", true, true));
        assertThat(canRead(t.ref("lea"), doc)).isTrue();
        assertThat(audit.recent(t.id, "identity.linked", 10)).singleElement()
                .satisfies(e -> assertThat(e.details()).containsEntry("method", "verified_email"));
    }

    @Test
    void emailCaseIsNormalizedButAliasesAndUnverifiedEmailsNeverMap() {
        var t = fixtures().tenant("ia");
        t.user("lea");
        t.sync();
        UUID upper = t.doc("upper", t.i("slack", "U-UPPER"));
        UUID alias = t.doc("alias", t.i("slack", "U-ALIAS"));
        UUID unverified = t.doc("unverified", t.i("slack", "U-UNVERIFIED"));
        t.source("slack", account("U-ALIAS", "lea+slack@x.test", true, true));
        t.source("slack", account("U-UNVERIFIED", "lea@x.test", false, true));
        assertThat(canRead(t.ref("lea"), alias)).isFalse();
        assertThat(canRead(t.ref("lea"), unverified)).isFalse();
        t.source("slack", account("U-UPPER", "LEA@X.Test", true, true));
        assertThat(canRead(t.ref("lea"), upper)).isTrue();
    }

    @Test
    void noMatchingUserMeansNobodyGetsTheAccountsAccess() {
        var t = fixtures().tenant("ia");
        t.user("lea");
        t.sync();
        UUID doc = t.doc("d", t.i("jira", "GHOST"));
        t.source("jira", account("GHOST", "ghost@x.test", true, true));
        assertThat(canRead(t.ref("lea"), doc)).isFalse();
        assertThat(sourceIdentities.list(t.id, "jira", true)).extracting(i -> i.sourceId()).contains("GHOST");
    }

    @Test
    void twoAccountsWithTheSameVerifiedEmailAreBothLeftUnmappedWhateverTheOrder() {
        var t = fixtures().tenant("ia");
        t.user("lea");
        t.sync();
        UUID first = t.doc("first", t.i("conf", "C-1"));
        UUID second = t.doc("second", t.i("conf", "C-2"));
        t.source("conf", account("C-1", "lea@x.test", true, true));
        assertThat(canRead(t.ref("lea"), first)).isTrue();
        // a second account claims the same person: we can't tell which is really her
        t.source("conf", account("C-2", "lea@x.test", true, true));
        assertThat(canRead(t.ref("lea"), first)).isFalse();
        assertThat(canRead(t.ref("lea"), second)).isFalse();
        // re-syncing in either order doesn't flip it back
        t.source("conf", account("C-1", "lea@x.test", true, true));
        t.source("conf", account("C-2", "lea@x.test", true, true));
        assertThat(canRead(t.ref("lea"), first)).isFalse();
        assertThat(sourceIdentities.list(t.id, "conf", true)).hasSize(2);
        // an admin resolves it
        sourceIdentities.setMapping(t.sourceIdentityId("conf", "C-2"), t.ref("lea").userId());
        assertThat(canRead(t.ref("lea"), second)).isTrue();
        assertThat(canRead(t.ref("lea"), first)).isFalse();
    }

    @Test
    void importChangingAUsersEmailMovesTheEmailMapping() {
        var t = fixtures().tenant("ia");
        t.user("lea");
        t.sync();
        UUID doc = t.doc("d", t.i("jira", "A1"));
        t.source("jira", account("A1", "lea@x.test", true, true));
        assertThat(canRead(t.ref("lea"), doc)).isTrue();
        // lea's email changes in the directory; the Jira account still says the old one
        var row = t.userRows.get("lea");
        t.userRows.put("lea", new IdentitySnapshot.User(row.id(), "lea.new@x.test", "lea", null, Map.of()));
        t.sync();
        assertThat(canRead(t.ref("lea"), doc)).isFalse();
    }

    @Test
    void unlinkingRemovesAccessImmediatelyEvenWhenCached() {
        var t = fixtures().tenant("ia");
        t.user("lea");
        t.sync();
        UUID doc = t.doc("d", t.i("jira", "A1"));
        t.source("jira", account("A1", "lea@x.test", true, true));
        assertThat(canRead(t.ref("lea"), doc)).isTrue();          // principals now cached
        sourceIdentities.setMapping(t.sourceIdentityId("jira", "A1"), null);
        assertThat(canRead(t.ref("lea"), doc)).isFalse();
        assertThat(visible(t.ref("lea"))).doesNotContain(doc);
        assertThat(audit.recent(t.id, "identity.unlinked", 10)).isNotEmpty();
        // automatic mapping won't quietly re-link it on the next sync
        t.source("jira", account("A1", "lea@x.test", true, true));
        assertThat(canRead(t.ref("lea"), doc)).isFalse();
    }

    @Test
    void reassigningAnAccountMovesAccessFromOneUserToTheOther() {
        var t = fixtures().tenant("ia");
        t.user("lea");
        t.user("max");
        t.sync();
        UUID doc = t.doc("d", t.i("slack", "U9"));
        t.source("slack", account("U9", "lea@x.test", true, true));
        assertThat(canRead(t.ref("lea"), doc)).isTrue();
        assertThat(canRead(t.ref("max"), doc)).isFalse();
        sourceIdentities.setMapping(t.sourceIdentityId("slack", "U9"), t.ref("max").userId());
        assertThat(canRead(t.ref("lea"), doc)).isFalse();
        assertThat(canRead(t.ref("max"), doc)).isTrue();
    }

    @Test
    void deactivatingTheSourceAccountOrTheUserRemovesAccess() {
        var t = fixtures().tenant("ia");
        t.user("lea");
        t.user("max");
        t.sync();
        UUID viaAccount = t.doc("acc", t.i("slack", "U1"));
        UUID everyone = t.doc("all", t.all());
        t.source("slack", account("U1", "lea@x.test", true, true));
        assertThat(canRead(t.ref("lea"), viaAccount)).isTrue();
        t.source("slack", account("U1", "lea@x.test", true, false));
        assertThat(canRead(t.ref("lea"), viaAccount)).isFalse();

        assertThat(canRead(t.ref("max"), everyone)).isTrue();
        t.disable("max");
        assertThat(canRead(t.ref("max"), everyone)).isFalse();
        assertThat(visible(t.ref("max"))).isEmpty();
        assertThat(audit.recent(t.id, "user.status_changed", 10)).isNotEmpty();
    }

    @Test
    void mappingStaysInsideTheTenant() {
        var a = fixtures().tenant("ia");
        var b = fixtures().tenant("ib");
        a.user("lea");
        a.sync();
        b.user("lea");
        b.sync();
        UUID docA = a.doc("d", a.i("jira", "SAME"));
        // the same account id and email in tenant b maps to b's lea, never a's
        b.source("jira", account("SAME", "lea@x.test", true, true));
        assertThat(canRead(a.ref("lea"), docA)).isFalse();
        a.source("jira", account("SAME", "lea@x.test", true, true));
        assertThat(canRead(a.ref("lea"), docA)).isTrue();
        assertThatThrownBy(() -> sourceIdentities.setMapping(b.sourceIdentityId("jira", "SAME"), a.ref("lea").userId()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
