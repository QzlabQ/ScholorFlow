package org.scholarflow.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.scholarflow.common.api.ObjectStorage;
import org.scholarflow.common.testing.RoleDatabase;
import org.scholarflow.search.api.SearchReader;
import org.scholarflow.search.api.SearchWriter;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;

class WebApplicationTest {
    @Test
    void startsHttpOnLoopback(@TempDir Path storage) throws Exception {
        try (RoleDatabase database = new RoleDatabase();
                ConfigurableApplicationContext context =
                        database.start(WebApplication.class, storage, RoleDatabase.Role.WEB)) {
            assertThat(context.isActive()).isTrue();
            assertThat(context.getBeansOfType(SearchReader.class)).hasSize(1);
            assertThat(context.getBeansOfType(SearchWriter.class)).isEmpty();
            assertThat(
                            org.slf4j.LoggerFactory.getLogger(
                                            "com.obs.services.internal.RestStorageService")
                                    .isWarnEnabled())
                    .isFalse();
            assertThat(context.getBeansOfType(ObjectStorage.class))
                    .containsOnlyKeys("sourceStorage", "proofStorage");
            assertThat(context.getEnvironment().getProperty("server.address"))
                    .isEqualTo("127.0.0.1");
            assertThat(context.getEnvironment().getProperty("local.server.port", Integer.class))
                    .isPositive();
            RoleDatabase.verifyRole(
                    context,
                    "sf_web_test",
                    "SELECT password_hash FROM account_credential LIMIT 0",
                    "UPDATE collection_task SET checkpoint = NULL WHERE false",
                    "UPDATE index_task SET attempts = 0 WHERE false",
                    "UPDATE merge_event SET decision_log_id = NULL WHERE false",
                    "UPDATE merge_event SET before_ref = 'changed' WHERE false",
                    "SELECT confirm_batch(null,null,null,null)",
                    "CREATE TABLE forbidden(id int)");
            assertThat(context.getBeansOfType(ScheduledAnnotationBeanPostProcessor.class))
                    .isEmpty();
        }
    }

    @Test
    void linksRollbackToOriginalMerge(@TempDir Path storage) throws Exception {
        try (RoleDatabase database = new RoleDatabase();
                var context = database.start(WebApplication.class, storage, RoleDatabase.Role.WEB);
                var web = context.getBean(DataSource.class).getConnection();
                var worker = database.openConnection(RoleDatabase.Role.WORKER);
                var setup = worker.createStatement();
                var query = web.createStatement()) {
            query.execute(
                    """
                    INSERT INTO user_account(login_name,credential_ref,roles)
                    VALUES ('reviewer','ref','{reviewer}');
                    INSERT INTO institution(name,is_public) VALUES ('master',true),('absorbed',false);
                    """);
            setup.executeUpdate(
                    """
                    INSERT INTO match_candidate(entity_type,left_id,right_id,evidence_level,evidence_ref,algorithm_version)
                    SELECT 'institution',m.id,a.id,'strong','sample','v1'
                    FROM institution m,institution a WHERE m.name='master' AND a.name='absorbed'
                    """);
            query.execute(
                    """
                    UPDATE match_candidate SET decision='accepted',reviewer_id=(SELECT id FROM user_account);
                    INSERT INTO audit_log(request_id,object_type,object_id,operator_id,action,reason)
                    SELECT gen_random_uuid(),'institution',left_id,reviewer_id,'merge','confirmed'
                    FROM match_candidate;
                    INSERT INTO merge_event(candidate_id,master_id,absorbed_id,decision_log_id,
                                            before_ref,provenance,algorithm_version)
                    SELECT c.id,c.left_id,c.right_id,a.id,'snapshot','{}',c.algorithm_version
                    FROM match_candidate c JOIN audit_log a ON a.object_id=c.left_id
                    """);
            assertThat(
                            query.executeUpdate(
                                    """
                    WITH undo AS (
                        INSERT INTO audit_log(request_id,object_type,object_id,operator_id,action,reason)
                        SELECT gen_random_uuid(),'merge',m.id,c.reviewer_id,'undoMerge','verified'
                        FROM merge_event m JOIN match_candidate c ON c.id=m.candidate_id
                        RETURNING id,object_id
                    )
                    UPDATE merge_event m SET rollback_log_id=undo.id FROM undo
                    WHERE m.id=undo.object_id AND m.rollback_log_id IS NULL
                    """))
                    .isOne();
            try (var rows =
                    query.executeQuery(
                            """
                    SELECT original.action,undo.action FROM merge_event m
                    JOIN audit_log original ON original.id=m.decision_log_id
                    JOIN audit_log undo ON undo.id=m.rollback_log_id AND undo.object_id=m.id
                    """)) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("merge");
                assertThat(rows.getString(2)).isEqualTo("undoMerge");
            }
        }
    }
}
