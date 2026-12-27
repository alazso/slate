--
-- PostgreSQL database dump
--

\restrict dWqVAMSCLQceVChaqcz9Eq5CKWfvgAG4VBJWGPMaHHWbdBZJW37tfOUiB7ZYaGr

-- Dumped from database version 17.11
-- Dumped by pg_dump version 17.11

SET statement_timeout = 0;
SET lock_timeout = 0;
SET idle_in_transaction_session_timeout = 0;
SET transaction_timeout = 0;
SET client_encoding = 'UTF8';
SET standard_conforming_strings = on;
SELECT pg_catalog.set_config('search_path', '', false);
SET check_function_bodies = false;
SET xmloption = content;
SET client_min_messages = warning;
SET row_security = off;

SET default_tablespace = '';

SET default_table_access_method = heap;

--
-- Name: cooldowns; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.cooldowns (
    uuid uuid NOT NULL,
    crate_id character varying(128) NOT NULL,
    last_open_at bigint NOT NULL
);


--
-- Name: crate_anchors; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.crate_anchors (
    id bigint NOT NULL,
    crate_id character varying(128) NOT NULL,
    world_key character varying(128) NOT NULL,
    x integer NOT NULL,
    y integer NOT NULL,
    z integer NOT NULL,
    created_at bigint NOT NULL
);


--
-- Name: crate_anchors_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

CREATE SEQUENCE public.crate_anchors_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: crate_anchors_id_seq; Type: SEQUENCE OWNED BY; Schema: public; Owner: -
--

ALTER SEQUENCE public.crate_anchors_id_seq OWNED BY public.crate_anchors.id;


--
-- Name: open_log; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.open_log (
    id bigint NOT NULL,
    uuid uuid NOT NULL,
    crate_id character varying(128) NOT NULL,
    prize_id character varying(128) NOT NULL,
    prize_name character varying(255) NOT NULL,
    key_type character varying(32) NOT NULL,
    opened_at bigint NOT NULL
);


--
-- Name: open_log_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

CREATE SEQUENCE public.open_log_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: open_log_id_seq; Type: SEQUENCE OWNED BY; Schema: public; Owner: -
--

ALTER SEQUENCE public.open_log_id_seq OWNED BY public.open_log.id;


--
-- Name: open_operation_steps; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.open_operation_steps (
    id bigint NOT NULL,
    operation_id character varying(255) NOT NULL,
    state character varying(32) NOT NULL,
    message character varying(512),
    created_at bigint NOT NULL
);


--
-- Name: open_operation_steps_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

CREATE SEQUENCE public.open_operation_steps_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: open_operation_steps_id_seq; Type: SEQUENCE OWNED BY; Schema: public; Owner: -
--

ALTER SEQUENCE public.open_operation_steps_id_seq OWNED BY public.open_operation_steps.id;


--
-- Name: open_operations; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.open_operations (
    operation_id character varying(255) NOT NULL,
    request_id character varying(255),
    uuid uuid NOT NULL,
    crate_id character varying(128) NOT NULL,
    key_type character varying(32) NOT NULL,
    state character varying(32) NOT NULL,
    prize_id character varying(128),
    error_message character varying(512),
    created_at bigint NOT NULL,
    updated_at bigint NOT NULL
);


--
-- Name: pending_prizes; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.pending_prizes (
    id bigint NOT NULL,
    uuid uuid NOT NULL,
    crate_id character varying(128) NOT NULL,
    prize_id character varying(128) NOT NULL,
    created_at bigint NOT NULL
);


--
-- Name: pending_prizes_id_seq; Type: SEQUENCE; Schema: public; Owner: -
--

CREATE SEQUENCE public.pending_prizes_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;


--
-- Name: pending_prizes_id_seq; Type: SEQUENCE OWNED BY; Schema: public; Owner: -
--

ALTER SEQUENCE public.pending_prizes_id_seq OWNED BY public.pending_prizes.id;


--
-- Name: pity; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.pity (
    uuid uuid NOT NULL,
    crate_id character varying(128) NOT NULL,
    count integer DEFAULT 0 NOT NULL
);


--
-- Name: slate_currencies; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.slate_currencies (
    id character varying(64) NOT NULL,
    name character varying(128) NOT NULL,
    symbol character varying(32),
    decimals integer DEFAULT 0 NOT NULL,
    default_balance text DEFAULT '0'::text NOT NULL,
    min_balance text DEFAULT '0'::text NOT NULL,
    max_balance text,
    transferable boolean DEFAULT false NOT NULL,
    enabled boolean DEFAULT true NOT NULL,
    created_at bigint NOT NULL,
    updated_at bigint NOT NULL
);


--
-- Name: slate_currency_balances; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.slate_currency_balances (
    account_type character varying(32) NOT NULL,
    account_id character varying(128) NOT NULL,
    currency_id character varying(64) NOT NULL,
    balance text NOT NULL,
    updated_at bigint NOT NULL
);


--
-- Name: slate_currency_transactions; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.slate_currency_transactions (
    id character varying(64) NOT NULL,
    operation_id character varying(255),
    transaction_key character varying(255),
    account_type character varying(32) NOT NULL,
    account_id character varying(128) NOT NULL,
    provider_id character varying(64) NOT NULL,
    currency_id character varying(64) NOT NULL,
    type character varying(64) NOT NULL,
    amount text NOT NULL,
    before_balance text,
    after_balance text,
    status character varying(64) NOT NULL,
    reason character varying(255) NOT NULL,
    metadata_json text,
    created_at bigint NOT NULL
);


--
-- Name: slate_schema_version; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.slate_schema_version (
    version integer NOT NULL,
    name character varying(128) NOT NULL,
    checksum character(64) NOT NULL,
    statements_done integer NOT NULL,
    applied_at bigint
);


--
-- Name: virtual_keys; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.virtual_keys (
    uuid uuid NOT NULL,
    crate_id character varying(128) NOT NULL,
    amount integer DEFAULT 0 NOT NULL
);


--
-- Name: crate_anchors id; Type: DEFAULT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.crate_anchors ALTER COLUMN id SET DEFAULT nextval('public.crate_anchors_id_seq'::regclass);


--
-- Name: open_log id; Type: DEFAULT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.open_log ALTER COLUMN id SET DEFAULT nextval('public.open_log_id_seq'::regclass);


--
-- Name: open_operation_steps id; Type: DEFAULT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.open_operation_steps ALTER COLUMN id SET DEFAULT nextval('public.open_operation_steps_id_seq'::regclass);


--
-- Name: pending_prizes id; Type: DEFAULT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.pending_prizes ALTER COLUMN id SET DEFAULT nextval('public.pending_prizes_id_seq'::regclass);


--
-- Data for Name: cooldowns; Type: TABLE DATA; Schema: public; Owner: -
--

COPY public.cooldowns (uuid, crate_id, last_open_at) FROM stdin;
6f1c2b7e-3a4d-4e5f-8a9b-0c1d2e3f4a5b	nebula_vault	1797508800000
d2e3f4a5-b6c7-4d8e-9f01-23456789abcd	inferno_cache	1797496215250
\.


--
-- Data for Name: crate_anchors; Type: TABLE DATA; Schema: public; Owner: -
--

COPY public.crate_anchors (id, crate_id, world_key, x, y, z, created_at) FROM stdin;
1	nebula_vault	minecraft:overworld	10	64	-20	1797595230000
2	inferno_cache	minecraft:the_nether	-5	70	3	1797595231000
3	market_cache	minecraft:overworld	0	70	0	1797595232000
\.


--
-- Data for Name: open_log; Type: TABLE DATA; Schema: public; Owner: -
--

COPY public.open_log (id, uuid, crate_id, prize_id, prize_name, key_type, opened_at) FROM stdin;
1	6f1c2b7e-3a4d-4e5f-8a9b-0c1d2e3f4a5b	nebula_vault	chorus_snack	<gray>Chorus Snack Pack</gray>	PHYSICAL	1797595213000
2	6f1c2b7e-3a4d-4e5f-8a9b-0c1d2e3f4a5b	nebula_vault	echo_compass	<aqua>Echo Compass</aqua>	VIRTUAL	1797595214000
3	d2e3f4a5-b6c7-4d8e-9f01-23456789abcd	inferno_cache	blaze_fuel	Blaze Fuel	VIRTUAL	1797595215000
4	80000000-0000-4000-8000-000000000001	market_cache	coin_purse	<yellow>Coin Purse</yellow>	VIRTUAL	1797595216000
\.


--
-- Data for Name: open_operation_steps; Type: TABLE DATA; Schema: public; Owner: -
--

COPY public.open_operation_steps (id, operation_id, state, message, created_at) FROM stdin;
1	cmd:6f1c2b7e-3a4d-4e5f-8a9b-0c1d2e3f4a5b:nebula_vault:1:0	CREATED	operation created	1797595217000
2	cmd:6f1c2b7e-3a4d-4e5f-8a9b-0c1d2e3f4a5b:nebula_vault:1:0	KEY_CONSUMED	key consumed	1797595218000
3	cmd:6f1c2b7e-3a4d-4e5f-8a9b-0c1d2e3f4a5b:nebula_vault:1:0	PRIZE_SELECTED	prize selected	1797595219000
4	cmd:6f1c2b7e-3a4d-4e5f-8a9b-0c1d2e3f4a5b:nebula_vault:1:0	DELIVERED	prize delivered	1797595220000
5	5d8e9f0a-1b2c-4d3e-8f4a-5b6c7d8e9f0a	CREATED	operation created	1797595221000
6	5d8e9f0a-1b2c-4d3e-8f4a-5b6c7d8e9f0a	KEY_CONSUMED	key consumed	1797595222000
7	5d8e9f0a-1b2c-4d3e-8f4a-5b6c7d8e9f0a	FAILED	inventory full	1797595223000
8	interact:80000000-0000-4000-8000-000000000001:nebula_vault:73500000000	CREATED	operation created	1797595224000
9	interact:80000000-0000-4000-8000-000000000001:nebula_vault:73500000000	KEY_CONSUMED	key consumed	1797595225000
10	interact:80000000-0000-4000-8000-000000000001:nebula_vault:73500000000	PRIZE_SELECTED	prize selected	1797595226000
11	interact:80000000-0000-4000-8000-000000000001:nebula_vault:73500000000	RECOVERABLE	delivery failed, queued pending	1797595227000
12	cmd:80000000-0000-4000-8000-000000000001:market_cache:3:0	CREATED	operation created	1797595228000
13	cmd:80000000-0000-4000-8000-000000000001:market_cache:3:0	KEY_CONSUMED	key consumed	1797595229000
\.


--
-- Data for Name: open_operations; Type: TABLE DATA; Schema: public; Owner: -
--

COPY public.open_operations (operation_id, request_id, uuid, crate_id, key_type, state, prize_id, error_message, created_at, updated_at) FROM stdin;
cmd:6f1c2b7e-3a4d-4e5f-8a9b-0c1d2e3f4a5b:nebula_vault:1:0	cmd:6f1c2b7e-3a4d-4e5f-8a9b-0c1d2e3f4a5b:nebula_vault:1:0	6f1c2b7e-3a4d-4e5f-8a9b-0c1d2e3f4a5b	nebula_vault	VIRTUAL	DELIVERED	echo_compass	\N	1797595217000	1797595220000
5d8e9f0a-1b2c-4d3e-8f4a-5b6c7d8e9f0a	\N	d2e3f4a5-b6c7-4d8e-9f01-23456789abcd	inferno_cache	PHYSICAL	FAILED	\N	inventory full	1797595221000	1797595223000
interact:80000000-0000-4000-8000-000000000001:nebula_vault:73500000000	interact:80000000-0000-4000-8000-000000000001:nebula_vault:73500000000	80000000-0000-4000-8000-000000000001	nebula_vault	VIRTUAL	RECOVERABLE	starfall_trident	delivery failed, queued pending	1797595224000	1797595227000
cmd:80000000-0000-4000-8000-000000000001:market_cache:3:0	cmd:80000000-0000-4000-8000-000000000001:market_cache:3:0	80000000-0000-4000-8000-000000000001	market_cache	VIRTUAL	KEY_CONSUMED	\N	\N	1797595228000	1797595229000
\.


--
-- Data for Name: pending_prizes; Type: TABLE DATA; Schema: public; Owner: -
--

COPY public.pending_prizes (id, uuid, crate_id, prize_id, created_at) FROM stdin;
1	6f1c2b7e-3a4d-4e5f-8a9b-0c1d2e3f4a5b	nebula_vault	echo_compass	1797595209000
2	6f1c2b7e-3a4d-4e5f-8a9b-0c1d2e3f4a5b	inferno_cache	blaze_fuel	1797595210000
3	80000000-0000-4000-8000-000000000001	nebula_vault	starfall_trident	1797595211000
4	80000000-0000-4000-8000-000000000001	market_cache	golden_ledger	1797595212000
\.


--
-- Data for Name: pity; Type: TABLE DATA; Schema: public; Owner: -
--

COPY public.pity (uuid, crate_id, count) FROM stdin;
6f1c2b7e-3a4d-4e5f-8a9b-0c1d2e3f4a5b	nebula_vault	3
d2e3f4a5-b6c7-4d8e-9f01-23456789abcd	inferno_cache	9
80000000-0000-4000-8000-000000000001	market_cache	6
\.


--
-- Data for Name: slate_currencies; Type: TABLE DATA; Schema: public; Owner: -
--

COPY public.slate_currencies (id, name, symbol, decimals, default_balance, min_balance, max_balance, transferable, enabled, created_at, updated_at) FROM stdin;
\.


--
-- Data for Name: slate_currency_balances; Type: TABLE DATA; Schema: public; Owner: -
--

COPY public.slate_currency_balances (account_type, account_id, currency_id, balance, updated_at) FROM stdin;
\.


--
-- Data for Name: slate_currency_transactions; Type: TABLE DATA; Schema: public; Owner: -
--

COPY public.slate_currency_transactions (id, operation_id, transaction_key, account_type, account_id, provider_id, currency_id, type, amount, before_balance, after_balance, status, reason, metadata_json, created_at) FROM stdin;
\.


--
-- Data for Name: slate_schema_version; Type: TABLE DATA; Schema: public; Owner: -
--

COPY public.slate_schema_version (version, name, checksum, statements_done, applied_at) FROM stdin;
1	init	bd3c9c79d8b8c6df47dfdd531e612b8e9bd6ef2c4a69677b2d0d9bf065051e91	6	1797595199000
2	anchors	1759c4c82efa22d8688ec54271dd72c605277073abb1e8816379ea163f3e5721	2	1797595199000
3	missing_core_tables	ea245141331748c0b249ef332878f3910d2b25154045c4d9211bebb23ac38274	5	1797595199000
4	open_operations	d5636e570eb830057e96db14b5802c1c40130558ae6fa03234b3aa10a0a05f59	5	1797595199000
5	open_operation_id_lengths	cc7f5a6278e5159a06a8a954324bbf214059df2e89fabdf51eb0b57363f0f269	2	1797595199000
6	open_log_indexes	79a4b5ded96e0c36acb0e9a045345acbd0c10f2a4f7efd4adff1f8d16a8425bf	2	1797595199000
7	currency	470ac58acc70f534b0fadacc525ccb96090c9b5769be31750b40314e52cf81d5	8	1797595199000
\.


--
-- Data for Name: virtual_keys; Type: TABLE DATA; Schema: public; Owner: -
--

COPY public.virtual_keys (uuid, crate_id, amount) FROM stdin;
6f1c2b7e-3a4d-4e5f-8a9b-0c1d2e3f4a5b	nebula_vault	7
6f1c2b7e-3a4d-4e5f-8a9b-0c1d2e3f4a5b	inferno_cache	3
d2e3f4a5-b6c7-4d8e-9f01-23456789abcd	nebula_vault	12
80000000-0000-4000-8000-000000000001	market_cache	4
\.


--
-- Name: crate_anchors_id_seq; Type: SEQUENCE SET; Schema: public; Owner: -
--

SELECT pg_catalog.setval('public.crate_anchors_id_seq', 3, true);


--
-- Name: open_log_id_seq; Type: SEQUENCE SET; Schema: public; Owner: -
--

SELECT pg_catalog.setval('public.open_log_id_seq', 4, true);


--
-- Name: open_operation_steps_id_seq; Type: SEQUENCE SET; Schema: public; Owner: -
--

SELECT pg_catalog.setval('public.open_operation_steps_id_seq', 13, true);


--
-- Name: pending_prizes_id_seq; Type: SEQUENCE SET; Schema: public; Owner: -
--

SELECT pg_catalog.setval('public.pending_prizes_id_seq', 4, true);


--
-- Name: cooldowns cooldowns_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.cooldowns
    ADD CONSTRAINT cooldowns_pkey PRIMARY KEY (uuid, crate_id);


--
-- Name: crate_anchors crate_anchors_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.crate_anchors
    ADD CONSTRAINT crate_anchors_pkey PRIMARY KEY (id);


--
-- Name: open_log open_log_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.open_log
    ADD CONSTRAINT open_log_pkey PRIMARY KEY (id);


--
-- Name: open_operation_steps open_operation_steps_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.open_operation_steps
    ADD CONSTRAINT open_operation_steps_pkey PRIMARY KEY (id);


--
-- Name: open_operations open_operations_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.open_operations
    ADD CONSTRAINT open_operations_pkey PRIMARY KEY (operation_id);


--
-- Name: pending_prizes pending_prizes_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.pending_prizes
    ADD CONSTRAINT pending_prizes_pkey PRIMARY KEY (id);


--
-- Name: pity pity_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.pity
    ADD CONSTRAINT pity_pkey PRIMARY KEY (uuid, crate_id);


--
-- Name: slate_currencies slate_currencies_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.slate_currencies
    ADD CONSTRAINT slate_currencies_pkey PRIMARY KEY (id);


--
-- Name: slate_currency_balances slate_currency_balances_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.slate_currency_balances
    ADD CONSTRAINT slate_currency_balances_pkey PRIMARY KEY (account_type, account_id, currency_id);


--
-- Name: slate_currency_transactions slate_currency_transactions_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.slate_currency_transactions
    ADD CONSTRAINT slate_currency_transactions_pkey PRIMARY KEY (id);


--
-- Name: slate_schema_version slate_schema_version_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.slate_schema_version
    ADD CONSTRAINT slate_schema_version_pkey PRIMARY KEY (version);


--
-- Name: virtual_keys virtual_keys_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.virtual_keys
    ADD CONSTRAINT virtual_keys_pkey PRIMARY KEY (uuid, crate_id);


--
-- Name: idx_currency_balances_currency; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_currency_balances_currency ON public.slate_currency_balances USING btree (currency_id);


--
-- Name: idx_currency_tx_account; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_currency_tx_account ON public.slate_currency_transactions USING btree (account_type, account_id, created_at DESC);


--
-- Name: idx_currency_tx_operation; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_currency_tx_operation ON public.slate_currency_transactions USING btree (operation_id);


--
-- Name: idx_currency_tx_provider_currency; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_currency_tx_provider_currency ON public.slate_currency_transactions USING btree (provider_id, currency_id, created_at DESC);


--
-- Name: idx_currency_tx_unique_op_key; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX idx_currency_tx_unique_op_key ON public.slate_currency_transactions USING btree (operation_id, transaction_key) WHERE ((operation_id IS NOT NULL) AND (transaction_key IS NOT NULL));


--
-- Name: idx_open_log_crate_opened_at; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_open_log_crate_opened_at ON public.open_log USING btree (crate_id, opened_at DESC);


--
-- Name: idx_open_log_uuid_crate; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_open_log_uuid_crate ON public.open_log USING btree (uuid, crate_id);


--
-- Name: idx_open_log_uuid_opened_at; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_open_log_uuid_opened_at ON public.open_log USING btree (uuid, opened_at DESC);


--
-- Name: idx_open_operation_steps_operation_created; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_open_operation_steps_operation_created ON public.open_operation_steps USING btree (operation_id, created_at);


--
-- Name: idx_open_operations_request_uuid_crate; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_open_operations_request_uuid_crate ON public.open_operations USING btree (request_id, uuid, crate_id);


--
-- Name: idx_open_operations_state_updated; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_open_operations_state_updated ON public.open_operations USING btree (state, updated_at);


--
-- Name: uq_crate_anchors_loc; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_crate_anchors_loc ON public.crate_anchors USING btree (world_key, x, y, z);


--
-- PostgreSQL database dump complete
--

\unrestrict dWqVAMSCLQceVChaqcz9Eq5CKWfvgAG4VBJWGPMaHHWbdBZJW37tfOUiB7ZYaGr

