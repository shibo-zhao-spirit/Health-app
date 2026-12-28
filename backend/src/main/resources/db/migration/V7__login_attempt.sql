CREATE TABLE login_attempt (
    username varchar(64) PRIMARY KEY,
    failures integer NOT NULL DEFAULT 0 CHECK (failures BETWEEN 0 AND 5),
    locked_until timestamptz
);
