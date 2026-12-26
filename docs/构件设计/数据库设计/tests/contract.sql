-- 在完成初始化的隔离库中运行。所有样例均回滚。
BEGIN;
SET LOCAL search_path=scholar,pg_catalog;
SET LOCAL plpgsql.check_asserts=on;
DO $$
DECLARE a uuid:=gen_random_uuid(); b uuid:=gen_random_uuid(); p uuid; s uuid; src uuid; t uuid;
 k uuid:=gen_random_uuid(); f uuid; c uuid; other uuid; ticket uuid; r uuid; code text;
BEGIN
 INSERT INTO user_account(id,login_name,credential_ref,roles) VALUES
 (a,'demo-user','test','{researcher}'),(b,'demo-admin','test','{admin}');
 INSERT INTO access_session(account_id,token_digest,expires_at) VALUES(a,repeat('a',64),now()+interval '1 hour');
 ASSERT EXISTS(SELECT FROM valid_session WHERE account_id=a);
 UPDATE user_account SET enabled=false WHERE id=a;
 ASSERT NOT EXISTS(SELECT FROM valid_session WHERE account_id=a);
 UPDATE user_account SET enabled=true WHERE id=a;
 UPDATE access_session SET revoked_at=clock_timestamp() WHERE account_id=a;
 ASSERT NOT EXISTS(SELECT FROM valid_session WHERE account_id=a);
 INSERT INTO request_receipt(principal,operation,request_key,request_digest,request_id)
 VALUES('account:'||a,'newClaim',k,repeat('b',64),gen_random_uuid());
 UPDATE request_receipt SET completed_at=clock_timestamp(),result_code=201,result_ref='local/receipt' WHERE request_key=k;
 BEGIN
  INSERT INTO request_receipt(principal,operation,request_key,request_digest,request_id)
  VALUES('account:'||a,'newClaim',k,repeat('b',64),gen_random_uuid());
  RAISE EXCEPTION '重复提交未拦截';
 EXCEPTION WHEN unique_violation THEN NULL; END;
 RAISE NOTICE 'PASS 停用账号、退出登录与并发请求去重键';
 INSERT INTO data_source(source_name,endpoint,license_note,enabled,verified_at) VALUES('样例','https://example.org','模拟',true,now()) RETURNING id INTO src;
 UPDATE data_source SET config_version='2',min_interval_ms=2000 WHERE id=src;
 ASSERT (SELECT count(*)=2 FROM source_config WHERE source_id=src);
 BEGIN
  INSERT INTO collection_task(source_id,config_version,request_key,name,mode,scope)
  VALUES(src,'1','old','旧配置','full','{"year_from":2025}');
  RAISE EXCEPTION '接受了过期配置';
 EXCEPTION WHEN check_violation THEN NULL; END;
 INSERT INTO collection_task(source_id,config_version,request_key,name,mode,scope)
 VALUES(src,'2','example','增量采集','incremental','{"updated_since":"2025-01-01T00:00:00Z"}') RETURNING id INTO t;
 UPDATE collection_task SET state='running',lease_id=gen_random_uuid(),lease_until=now()+interval '10 minutes',started_at=clock_timestamp() WHERE id=t;
 UPDATE collection_task SET state='failed',lease_id=NULL,lease_until=NULL,failure_stage='fetch',failed_at=statement_timestamp(),last_error='限流',
 error_code='SOURCE_RATE_LIMITED',retryable=true,next_run_at=statement_timestamp()+interval '3 minutes' WHERE id=t;
 BEGIN PERFORM control_task(t,2,b,'stop',gen_random_uuid());RAISE EXCEPTION '过期版本被接受';
 EXCEPTION WHEN raise_exception THEN IF sqlerrm<>'CONFLICT' THEN RAISE; END IF; END;
 ASSERT control_task(t,3,b,'retry',gen_random_uuid())=4;
 ASSERT (SELECT retry_count=1 AND state='retry' AND next_run_at>=failed_at+interval '3 minutes' FROM collection_task WHERE id=t);
 ASSERT control_task(t,4,b,'stop',gen_random_uuid())=5;
 ASSERT (SELECT state='stopped' AND processed_count=0 FROM task_progress WHERE task_id=t);
 INSERT INTO collection_task(source_id,config_version,request_key,name,mode,scope,scheduled_at)
 VALUES(src,'2','planned','提前执行','full','{"year_from":2025}',now()+interval '1 day') RETURNING id INTO other;
 ASSERT control_task(other,1,b,'start',gen_random_uuid())=2;
 ASSERT (SELECT state='queued' AND next_run_at<=clock_timestamp() AND scheduled_at>clock_timestamp() FROM collection_task WHERE id=other);
 ASSERT (SELECT count(*)=1 FROM task_attempt WHERE task_id=t AND ended_at IS NOT NULL);
 RAISE NOTICE 'PASS 过期版本、来源快照、失败历史、等待与停止';
 INSERT INTO scholar(name) VALUES('测试学者') RETURNING id INTO s;
 INSERT INTO scholar_portal(scholar_id) VALUES(s) RETURNING id INTO p;
 INSERT INTO claim_application(portal_id,applicant_id) VALUES(p,a) RETURNING id INTO c;
 INSERT INTO claim_application(portal_id,applicant_id) VALUES(p,b) RETURNING id INTO other;
 INSERT INTO claim_draft(application_id,applicant_id,statement) VALUES(c,a,'草稿');
 INSERT INTO claim_attachment(application_id,applicant_id,raw_ref,media_type,size_bytes)
 VALUES(c,a,'private/a','application/pdf',10485760) RETURNING id INTO f;
 BEGIN INSERT INTO claim_attachment(application_id,applicant_id,raw_ref,media_type,size_bytes)
 VALUES(c,a,'private/b','application/pdf',10485761);RAISE EXCEPTION '接受了超限附件';
 EXCEPTION WHEN check_violation THEN NULL; END;
 BEGIN INSERT INTO claim_submission(application_id,applicant_id,material_version,request_key,statement,evidence_refs,doi,consent)
 VALUES(c,a,1,'doi','仅论文','{x}','10.1000/x',true);RAISE EXCEPTION '仅凭 DOI 允许提交';
 EXCEPTION WHEN check_violation THEN NULL; END;
 INSERT INTO claim_submission(application_id,applicant_id,material_version,request_key,statement,evidence_refs,institution_url,consent)
 VALUES(c,a,1,'first','本人申请','{ref}','https://example.org/person',true),
 (other,b,1,'other','本人申请','{ref}','https://example.org/b',true);
 BEGIN INSERT INTO submission_attachment VALUES(other,1,1,f);RAISE EXCEPTION '跨申请附件';
 EXCEPTION WHEN foreign_key_violation THEN NULL; END;
 INSERT INTO submission_attachment VALUES(c,1,1,f);
 UPDATE claim_application SET version=2,state='submitted',statement='本人申请' WHERE id=c;
 ASSERT NOT EXISTS(SELECT FROM claim_draft WHERE application_id=c);
 UPDATE claim_application SET version=3,state='verifying' WHERE id=c;
 UPDATE claim_application SET version=4,state='reviewing' WHERE id=c;
 BEGIN PERFORM decide_claim(c,4,b,'rejected','太短',gen_random_uuid());RAISE EXCEPTION '驳回原因过短';
 EXCEPTION WHEN check_violation THEN NULL; END;
 PERFORM decide_claim(c,4,b,'rejected','请提供能够核实当前任职情况的主页。',gen_random_uuid());
 INSERT INTO claim_draft(application_id,applicant_id,statement) VALUES(c,a,'补充中');
 ASSERT (SELECT state='rejected' AND version=5 FROM claim_application WHERE id=c);
 INSERT INTO claim_submission(application_id,applicant_id,material_version,request_key,statement,evidence_refs,institution_url,consent)
 VALUES(c,a,2,'again','已补充','{ref2}','https://example.org/staff',true);
 UPDATE claim_application SET version=6,state='submitted',material_version=2,statement='已补充',decision_reason=NULL,reviewer_id=NULL WHERE id=c;
 ASSERT (SELECT count(*)=2 FROM claim_submission WHERE application_id=c);
 ASSERT NOT EXISTS(SELECT FROM claim_draft WHERE application_id=c);
 RAISE NOTICE 'PASS 证明类型、文件大小、跨申请引用、驳回原因与补交版本';
 SELECT id INTO r FROM notification_event WHERE target_id=c LIMIT 1;
 FOR n IN 1..4 LOOP
  INSERT INTO delivery_attempt(event_id,channel,attempt_no,state) VALUES(r,'email',n,'pending');
  UPDATE delivery_attempt SET state='failed',attempted_at=clock_timestamp() WHERE event_id=r AND attempt_no=n;
 END LOOP;
 BEGIN INSERT INTO delivery_attempt(event_id,channel,attempt_no,state) VALUES(r,'email',5,'pending');
 RAISE EXCEPTION '超限自动重试';EXCEPTION WHEN check_violation THEN NULL;END;
 INSERT INTO delivery_attempt(event_id,channel,attempt_no,state,requested_by,resend_reason) VALUES(r,'email',5,'pending',b,'外部渠道恢复');
 UPDATE delivery_attempt SET state='sent',attempted_at=clock_timestamp() WHERE event_id=r AND attempt_no=5;
 BEGIN INSERT INTO delivery_attempt(event_id,channel,attempt_no,state,requested_by,resend_reason) VALUES(r,'email',6,'pending',b,'重发');
 RAISE EXCEPTION '已成功的渠道重复投递';EXCEPTION WHEN check_violation THEN NULL;END;
 INSERT INTO correction_request(request_key,target_type,target_id,expected_version,issue_type,reason,evidence_ref,receipt_digest)
 VALUES('fix','scholar',s,1,'metadata','更正姓名','https://example.org/staff',repeat('e',64)) RETURNING id INTO ticket;
 UPDATE correction_request SET state='processing',handler_id=b WHERE id=ticket;
 INSERT INTO correction_revision(correction_id,expected_version,handler_id,changes,reason)
 VALUES(ticket,1,b,'[{"property":"name","new_value":"李青","evidence_url":"https://example.org/staff"}]','已确认') RETURNING id INTO r;
 BEGIN UPDATE correction_request SET state='accepted',resolution_ref=gen_random_uuid(),decision_reason='采纳' WHERE id=ticket;
 RAISE EXCEPTION '采用无关修订';EXCEPTION WHEN foreign_key_violation THEN NULL;END;
 UPDATE scholar SET name='李青',version=version+1 WHERE id=s AND version=1;
 UPDATE correction_request SET state='accepted',resolution_ref=r,decision_reason='采纳' WHERE id=ticket;
 ASSERT (SELECT resolution_ref=r FROM correction_request WHERE id=ticket);
 INSERT INTO annual_coverage(scope_digest,year,evidence_ref,verified_at) VALUES('sample',2025,'sample/coverage',now());
 ASSERT (SELECT data_version=(SELECT version FROM cache_epoch WHERE namespace='public') FROM annual_coverage WHERE scope_digest='sample');
 RAISE NOTICE 'PASS 纠错处理、修订归属和年度覆盖证据';
END$$;
SET CONSTRAINTS ALL IMMEDIATE;
ROLLBACK;
