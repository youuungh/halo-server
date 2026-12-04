-- 봇이 직접 만들던 테이블, 이미 있으면 건너뜀
CREATE TABLE IF NOT EXISTS automation_jobs (id SERIAL PRIMARY KEY, job_key VARCHAR(96) NOT NULL, kind VARCHAR(20) NOT NULL, run_at TIMESTAMP NOT NULL, payload TEXT NOT NULL, status VARCHAR(20) DEFAULT 'PENDING' NOT NULL, attempts INT DEFAULT 0 NOT NULL, "error" TEXT NULL, result_id INT NULL, actor_id INT NULL, finished_at TIMESTAMP NULL, created_at TIMESTAMP NOT NULL, CONSTRAINT automation_jobs_job_key_unique UNIQUE (job_key));
CREATE INDEX IF NOT EXISTS automation_jobs_status_run_at ON automation_jobs (status, run_at);
CREATE INDEX IF NOT EXISTS automation_jobs_kind_actor_id ON automation_jobs (kind, actor_id);
CREATE TABLE IF NOT EXISTS automation_settings ("name" VARCHAR(50) PRIMARY KEY, "value" TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS automation_ai_usage ("day" VARCHAR(10), model VARCHAR(60), ok INT DEFAULT 0 NOT NULL, failed INT DEFAULT 0 NOT NULL, CONSTRAINT pk_automation_ai_usage PRIMARY KEY ("day", model));
