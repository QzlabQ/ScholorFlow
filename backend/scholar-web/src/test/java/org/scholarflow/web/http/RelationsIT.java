package org.scholarflow.web.http;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.web.WebApplication;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class RelationsIT {
    private String root;
    private ObjectMapper mapper;

    // T-27、T-28：两份原件对应同一论文，两位同名作者中一人发表后更换了单位。
    @Test
    void countsVerifiedRelationshipsAndImmediatelyExcludesWithdrawnPapers(@TempDir Path storage)
            throws Exception {
        try (var db = new RoleDatabase();
                var app = db.start(WebApplication.class, storage, RoleDatabase.Role.WEB);
                var web = db.openConnection(RoleDatabase.Role.WEB);
                var worker = db.openConnection(RoleDatabase.Role.WORKER);
                var setup = web.createStatement();
                var seed = worker.createStatement();
                var client = HttpClient.newHttpClient()) {
            root =
                    "http://127.0.0.1:"
                            + app.getEnvironment().getRequiredProperty("local.server.port")
                            + "/api/v1/statistics";
            mapper = app.getBean(ObjectMapper.class);
            seedWorks(setup, seed);
            var summary = get(client, "?metric=achievement_count&dimensions=year", 200);
            assertThat(summary.path("sample_count").asInt()).isOne();
            assertThat(get(client, "?metric=achievement_count", 400).get("code").asString())
                    .isEqualTo("INVALID_INPUT");
            var ranks = get(client, "institutions?type=paper&year_from=2021", 200);
            assertThat(ranks.get("sample_count").intValue()).isOne();
            assertThat(ranks.get("unassigned_count").intValue()).isZero();
            assertThat(ranks.at("/filters/type/0").asString()).isEqualTo("paper");
            assertThat(ranks.get("items").size()).isEqualTo(2);
            assertThat(ranks.at("/items/0/name").asString()).isEqualTo("A");
            assertThat(ranks.at("/items/1/name").asString()).isEqualTo("B");
            for (var row : ranks.get("items")) {
                assertThat(row.get("place").intValue()).isOne();
                assertThat(row.get("count").intValue()).isOne();
            }
            assertThat(get(client, "institutions?limit=1", 200).get("truncated").booleanValue())
                    .isTrue();

            var institution = ranks.at("/items/0/institution_id").asString();
            var byInstitution = get(client, "institutions?institution_id=" + institution, 200);
            assertThat(byInstitution.get("sample_count").intValue()).isOne();
            assertThat(byInstitution.at("/filters/institution_id/0").asString())
                    .isEqualTo(institution);
            var network = get(client, "collaborations", 200);
            assertThat(network.get("nodes").size()).isEqualTo(2);
            assertThat(network.get("edges").size()).isOne();
            assertThat(network.at("/edges/0/weight").intValue()).isOne();
            assertThat(network.at("/nodes/0/name").asString()).isEqualTo("同名");
            assertThat(network.at("/nodes/1/name").asString()).isEqualTo("同名");
            var first = network.at("/nodes/0/id").asString();
            var second = network.at("/nodes/1/id").asString();
            assertThat(first).isLessThan(second);
            assertThat(network.at("/edges/0/first_id").asString()).isEqualTo(first);
            assertThat(network.at("/edges/0/second_id").asString()).isEqualTo(second);
            assertThat(network.get("node_limit").intValue()).isEqualTo(100);
            assertThat(network.get("min_weight").intValue()).isOne();
            assertThat(network.get("low_sample").booleanValue()).isTrue();
            var filtered =
                    get(
                            client,
                            "collaborations?author_id=" + first + "&min_weight=2&node_limit=2",
                            200);
            assertThat(filtered.at("/filters/author_id/0").asString()).isEqualTo(first);
            assertThat(filtered.get("sample_count").intValue()).isOne();
            assertThat(filtered.get("truncated").booleanValue()).isTrue();
            assertThat(filtered.get("nodes").size()).isZero();
            assertThat(filtered.get("edges").size()).isZero();

            for (String invalid :
                    List.of(
                            "institutions?limit=0",
                            "institutions?limit=101",
                            "institutions?limit=1&limit=2",
                            "institutions?year_from=2023&year_to=2022",
                            "institutions?type=paper&type=paper",
                            "collaborations?type=paper",
                            "collaborations?node_limit=1",
                            "collaborations?node_limit=101",
                            "collaborations?min_weight=0",
                            "collaborations?author_id=invalid")) {
                assertThat(get(client, invalid, 400).get("code").asString())
                        .isEqualTo("INVALID_INPUT");
            }

            // 同一公开版本的资料时间不随请求变化。
            assertThat(network.get("updated_at")).isEqualTo(ranks.get("updated_at"));
            assertThat(get(client, "collaborations", 200).get("updated_at"))
                    .isEqualTo(network.get("updated_at"));

            seed.executeUpdate(
                    """
                    UPDATE achievement_institution SET institution_id=(SELECT id FROM institution WHERE name='C')
                    WHERE institution_id=(SELECT id FROM institution WHERE name='A')
                    """);
            var reassigned = get(client, "institutions", 200);
            assertThat(reassigned.at("/items/0/name").asString()).isEqualTo("B");
            assertThat(reassigned.at("/items/1/name").asString()).isEqualTo("C");
            assertNewVersion(ranks, reassigned);

            seed.executeUpdate(
                    """
                    UPDATE scholar SET is_public=false
                    WHERE id=(SELECT scholar_id FROM contribution WHERE position_no=2)
                    """);
            var hidden = get(client, "collaborations", 200);
            assertThat(hidden.get("sample_count").intValue()).isOne();
            assertThat(hidden.get("edges").size()).isZero();
            assertNewVersion(reassigned, hidden);

            seed.executeUpdate(
                    """
                    UPDATE scholar SET is_public=true
                    WHERE id=(SELECT scholar_id FROM contribution WHERE position_no=2)
                    """);
            var restored = get(client, "collaborations", 200);
            assertThat(restored.get("edges").size()).isOne();
            assertNewVersion(hidden, restored);

            seed.executeUpdate(
                    "UPDATE achievement SET visibility='private', record_version=record_version+1");
            var withdrawn = get(client, "collaborations", 200);
            assertNewVersion(restored, withdrawn);
            assertThat(withdrawn.get("sample_count").intValue()).isZero();
            assertThat(withdrawn.get("edges").size()).isZero();
            var empty = get(client, "institutions", 200);
            assertThat(empty.get("items").size()).isZero();
            assertThat(empty.get("updated_at")).isEqualTo(withdrawn.get("updated_at"));
        }
    }

    private static void assertNewVersion(JsonNode before, JsonNode after) {
        assertThat(after.get("data_version").longValue())
                .isGreaterThan(before.get("data_version").longValue());
        assertThat(Instant.parse(after.get("updated_at").asString()))
                .isAfter(Instant.parse(before.get("updated_at").asString()));
    }

    private JsonNode get(HttpClient client, String path, int status) throws Exception {
        var request =
                HttpRequest.newBuilder(URI.create(root + (path.startsWith("?") ? "" : "/") + path))
                        .build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(path).isEqualTo(status);
        OperationEvidence.record("GET", request.uri().getPath(), response.statusCode());
        assertThat(response.headers().firstValue("X-Schema-Version")).contains("1.0");
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
        var body = mapper.readTree(response.body());
        assertThat(body.get("request_id").asString())
                .isEqualTo(response.headers().firstValue("X-Request-Id").orElseThrow());
        assertThat(body.get("schema_version").asString()).isEqualTo("1.0");
        return body;
    }

    private static void seedWorks(Statement setup, Statement seed) throws Exception {
        setup.execute(
                """
            INSERT INTO data_source(source_name,endpoint,license_note,verified_at,enabled)
            VALUES ('one','https://example.invalid/a','test',now(),true),
                   ('two','https://example.invalid/b','test',now(),true);
            """);
        seed.execute(
                """
            SELECT set_config('sf.request_id',gen_random_uuid()::text,false),
                   set_config('sf.system_actor','test',false),set_config('sf.reason','fixture',false);
            DO $$
            DECLARE
                first_author uuid; second_author uuid; hidden uuid; paper_id uuid;
                old_org uuid; new_org uuid; other_org uuid; hidden_org uuid;
            BEGIN
                INSERT INTO scholar(name,is_public) VALUES ('同名',true) RETURNING id INTO first_author;
                INSERT INTO scholar(name,is_public) VALUES ('同名',true) RETURNING id INTO second_author;
                INSERT INTO scholar(name) VALUES ('private') RETURNING id INTO hidden;
                INSERT INTO institution(name,is_public) VALUES ('A',true) RETURNING id INTO old_org;
                INSERT INTO institution(name,is_public) VALUES ('B',true) RETURNING id INTO other_org;
                INSERT INTO institution(name,is_public) VALUES ('C',true) RETURNING id INTO new_org;
                INSERT INTO institution(name) VALUES ('private') RETURNING id INTO hidden_org;
                INSERT INTO affiliation(scholar_id,institution_id,start_on,end_on,evidence_ref)
                VALUES (first_author,old_org,'2020-01-01','2022-12-31','old'),
                       (first_author,new_org,'2023-01-01',null,'new');
                INSERT INTO source_record(source_id,source_url,collected_at,last_seen_at,license_note,raw_ref,digest)
                SELECT id,endpoint,now(),now(),'test',source_name,repeat('a',64) FROM data_source;
                INSERT INTO achievement(type,title,title_normalized,year,primary_source_id,review_status,visibility)
                VALUES ('paper','Paper','paper',2021,(SELECT id FROM source_record WHERE raw_ref='one'),
                        'reviewed','public') RETURNING id INTO paper_id;
                INSERT INTO achievement_source SELECT id,paper_id FROM source_record;
                INSERT INTO paper(achievement_id) VALUES(paper_id);
                INSERT INTO contribution(achievement_id,raw_name,position_no,scholar_id,confirmed)
                VALUES (paper_id,'同名',1,first_author,true),(paper_id,'同名',2,second_author,true),
                       (paper_id,'alias',3,first_author,true),(paper_id,'private',4,hidden,true),
                       (paper_id,'unknown',5,null,false);
                INSERT INTO achievement_institution VALUES (paper_id,old_org),(paper_id,other_org),(paper_id,hidden_org);
            END $$;
            """);
    }
}
