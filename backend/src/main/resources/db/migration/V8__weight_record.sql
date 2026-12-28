CREATE TABLE weight_record (
    user_id bigint NOT NULL REFERENCES sys_user(id),
    date date NOT NULL,
    weight_kg numeric(4,1) NOT NULL CHECK (weight_kg BETWEEN 30 AND 200),
    PRIMARY KEY (user_id, date)
);
