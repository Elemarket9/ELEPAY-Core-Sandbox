-- Know-your-business file for each merchant: the business profile, the people behind it, and its documents.
CREATE TABLE merchant_kyb_profile (
    merchant_id                      uuid PRIMARY KEY REFERENCES merchant(id) ON DELETE CASCADE,
    business_type                    varchar(40),
    registration_number              varchar(40),
    tin                              varchar(20),
    incorporation_date               date,
    industry                         varchar(40),
    description                      varchar(1000),
    website                          varchar(300),
    digital_address                  varchar(20),
    street_address                   varchar(300),
    city                             varchar(80),
    region                           varchar(40),
    expected_monthly_volume_pesewas  bigint CHECK (expected_monthly_volume_pesewas IS NULL OR expected_monthly_volume_pesewas >= 0),
    average_ticket_pesewas           bigint CHECK (average_ticket_pesewas IS NULL OR average_ticket_pesewas >= 0),
    sells_online                     boolean NOT NULL DEFAULT false,
    status                           varchar(24) NOT NULL DEFAULT 'DRAFT'
        CHECK (status IN ('DRAFT', 'SUBMITTED', 'CHANGES_REQUESTED', 'APPROVED', 'REJECTED')),
    terms_version                    varchar(20),
    terms_accepted_at                timestamptz,
    terms_accepted_by                text,
    submitted_at                     timestamptz,
    submitted_by                     text,
    reviewer_note                    varchar(1000),
    reviewed_by                      text,
    reviewed_at                      timestamptz,
    updated_at                       timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE merchant_kyb_person (
    id                uuid PRIMARY KEY,
    merchant_id       uuid NOT NULL REFERENCES merchant(id) ON DELETE CASCADE,
    full_name         varchar(200) NOT NULL,
    is_director       boolean NOT NULL DEFAULT false,
    ownership_bps     integer NOT NULL DEFAULT 0 CHECK (ownership_bps BETWEEN 0 AND 10000),
    date_of_birth     date,
    nationality       varchar(2),
    id_document_hash  text NOT NULL,
    id_document_last3 varchar(3) NOT NULL,
    is_pep            boolean NOT NULL DEFAULT false,
    pep_details       varchar(500),
    created_at        timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_kyb_person_merchant ON merchant_kyb_person(merchant_id);

CREATE TABLE merchant_kyb_document (
    id                 uuid PRIMARY KEY,
    merchant_id        uuid NOT NULL REFERENCES merchant(id) ON DELETE CASCADE,
    document_type      varchar(40) NOT NULL,
    person_id          uuid REFERENCES merchant_kyb_person(id) ON DELETE CASCADE,
    file_name          varchar(200) NOT NULL,
    content_type       varchar(40) NOT NULL,
    size_bytes         integer NOT NULL CHECK (size_bytes > 0),
    sha256             varchar(64) NOT NULL,
    encrypted_content  text NOT NULL,
    status             varchar(16) NOT NULL DEFAULT 'UPLOADED' CHECK (status IN ('UPLOADED', 'ACCEPTED', 'REJECTED')),
    review_note        varchar(500),
    uploaded_by        text NOT NULL,
    uploaded_at        timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_kyb_document_merchant ON merchant_kyb_document(merchant_id);
