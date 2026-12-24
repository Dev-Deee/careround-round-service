-- The schema as Hibernate built it before Flyway. Databases from that time are taken over as version 1 without running this.

CREATE TABLE public.emergency_episodes (
    id uuid NOT NULL,
    declared_at timestamp(6) with time zone NOT NULL,
    declared_by uuid NOT NULL,
    idempotency_key character varying(255) NOT NULL,
    patient_id uuid NOT NULL,
    resolved_at timestamp(6) with time zone,
    resolved_by uuid,
    ward_id uuid
);

CREATE TABLE public.note_addenda (
    id uuid NOT NULL,
    author_id uuid NOT NULL,
    content text NOT NULL,
    created_at timestamp(6) with time zone NOT NULL,
    note_id uuid NOT NULL
);

CREATE TABLE public.notes (
    id uuid NOT NULL,
    author_id uuid NOT NULL,
    carry_forward_source_note_id uuid,
    committed_at timestamp(6) with time zone,
    content text NOT NULL,
    context character varying(255) NOT NULL,
    created_at timestamp(6) with time zone NOT NULL,
    is_carried_forward boolean NOT NULL,
    patient_id uuid NOT NULL,
    round_id uuid,
    status character varying(255) NOT NULL,
    CONSTRAINT notes_context_check CHECK (context IN ('ROUND', 'EMERGENCY', 'DISCHARGE')),
    CONSTRAINT notes_status_check CHECK (status IN ('DRAFT', 'COMMITTED'))
);

CREATE TABLE public.outbox_events (
    id uuid NOT NULL,
    attempts integer NOT NULL,
    created_at timestamp(6) with time zone NOT NULL,
    event_type character varying(255) NOT NULL,
    idempotency_key character varying(255) NOT NULL,
    last_attempt_at timestamp(6) with time zone,
    next_retry_at timestamp(6) with time zone NOT NULL,
    payload text NOT NULL,
    status character varying(255) NOT NULL,
    CONSTRAINT outbox_events_status_check CHECK (status IN ('PENDING', 'SENT', 'DELIVERED', 'FAILED', 'DEAD_LETTER'))
);

CREATE TABLE public.round_patient_review_acknowledged_tasks (
    review_id uuid NOT NULL,
    acknowledged_at timestamp(6) with time zone,
    acknowledged_by uuid,
    care_task_id uuid NOT NULL
);

CREATE TABLE public.round_patient_reviews (
    id uuid NOT NULL,
    clinical_note_id uuid,
    patient_id uuid NOT NULL,
    resolved_by_doctor_id uuid,
    reviewed_at timestamp(6) with time zone,
    round_id uuid NOT NULL,
    state character varying(255) NOT NULL,
    status_summary character varying(255),
    tasks_acknowledged boolean NOT NULL,
    CONSTRAINT round_patient_reviews_state_check CHECK (state IN ('PENDING', 'SUSPENDED', 'RESOLVED', 'CARRIED_FORWARD', 'DISCHARGED'))
);

CREATE TABLE public.rounds (
    id uuid NOT NULL,
    conducted_by uuid,
    created_at timestamp(6) with time zone,
    created_by uuid,
    ended_at timestamp(6) with time zone,
    public_id uuid NOT NULL,
    scheduled_for timestamp(6) with time zone,
    started_at timestamp(6) with time zone,
    status character varying(255) NOT NULL,
    ward_id uuid NOT NULL,
    CONSTRAINT rounds_status_check CHECK (status IN ('SCHEDULED', 'IN_PROGRESS', 'COMPLETED'))
);

ALTER TABLE ONLY public.emergency_episodes
    ADD CONSTRAINT emergency_episodes_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.note_addenda
    ADD CONSTRAINT note_addenda_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.notes
    ADD CONSTRAINT notes_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.outbox_events
    ADD CONSTRAINT outbox_events_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.round_patient_reviews
    ADD CONSTRAINT round_patient_reviews_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.rounds
    ADD CONSTRAINT rounds_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.round_patient_review_acknowledged_tasks
    ADD CONSTRAINT uk_review_acknowledged_task UNIQUE (review_id, care_task_id);

ALTER TABLE ONLY public.rounds
    ADD CONSTRAINT ukdiq7t9i28xmjgbqi8dvfkoj9d UNIQUE (public_id);

ALTER TABLE ONLY public.emergency_episodes
    ADD CONSTRAINT uki22y3n9smnklukqx7bi6sbf32 UNIQUE (idempotency_key);

ALTER TABLE ONLY public.outbox_events
    ADD CONSTRAINT ukndatjktgs02jyasj8s7onvfsb UNIQUE (idempotency_key);

CREATE INDEX idx_outbox_status_retry ON public.outbox_events USING btree (status, next_retry_at);

ALTER TABLE ONLY public.round_patient_review_acknowledged_tasks
    ADD CONSTRAINT fkachnvm88hmpm86vmhydqfdu0a FOREIGN KEY (review_id) REFERENCES public.round_patient_reviews(id);

