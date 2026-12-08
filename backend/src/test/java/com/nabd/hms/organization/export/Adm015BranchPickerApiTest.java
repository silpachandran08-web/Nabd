package com.nabd.hms.organization.export;

import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** ADM-015 branch picker: the options list is the owner's own branches only, and the start audit names the branch scope. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Adm015BranchPickerApiTest extends ApiTestBase {

    @Test
    void pickerListsOnlyTheBrandOwnersBranches_neverAnotherBrandsClinic() throws Exception {
        SeededOwner owner = seedOwner("adm015-pk-" + UUID.randomUUID().toString().substring(0, 8) + "@a.test");
        SeededBrand brand = seedBrand(owner, "Brand");
        SeededTenant a = seedClinicInBrand(brand);
        SeededTenant b = seedClinicInBrand(brand);
        SeededTenant foreign = seedTenant();
        ResponseEntity<Map> sel = exchange("/v1/owners/workspaces/select", HttpMethod.POST,
                authedJsonBody(ownerLoginPendingToken(owner), Map.of("clinicId", a.id().toString())), Map.class);
        assertThat(sel.getStatusCode()).isEqualTo(HttpStatus.OK);
        String token = (String) sel.getBody().get("accessToken");

        ResponseEntity<List> r = exchange("/v1/setup/export-branches", HttpMethod.GET, authed(token), List.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> rows = r.getBody();
        assertThat(rows).extracting(m -> m.get("id")).contains(a.id().toString(), b.id().toString()).doesNotContain(foreign.id().toString());
        assertThat(rows).filteredOn(m -> a.id().toString().equals(m.get("id"))).singleElement().satisfies(m -> assertThat(m).containsEntry("current", true));
        assertThat(exchange("/v1/setup/export-branches", HttpMethod.GET, org.springframework.http.HttpEntity.EMPTY, Map.class).getStatusCode()).isIn(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN);
    }
}
