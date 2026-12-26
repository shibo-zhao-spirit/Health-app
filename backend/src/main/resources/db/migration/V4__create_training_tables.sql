CREATE TABLE exercise (
    id             bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name           text NOT NULL UNIQUE CHECK (btrim(name) <> ''),
    body_part      text NOT NULL CHECK (body_part IN ('push', 'pull', 'legs', 'abs')),
    equipment_type text NOT NULL CHECK (btrim(equipment_type) <> '')
);

INSERT INTO exercise (name, body_part, equipment_type) VALUES
    ('杠铃卧推',       'push', 'barbell'),
    ('哑铃卧推',       'push', 'dumbbell'),
    ('哑铃推肩',       'push', 'dumbbell'),
    ('哑铃侧平举',     'push', 'dumbbell'),
    ('龙门架绳索下压', 'push', 'cable'),
    ('史密斯卧推',     'push', 'smith'),
    ('坐姿推胸',       'push', 'chest_press'),
    ('蝴蝶机夹胸',     'push', 'pec_deck'),
    ('杠铃划船',       'pull', 'barbell'),
    ('单臂哑铃划船',   'pull', 'dumbbell'),
    ('哑铃弯举',       'pull', 'dumbbell'),
    ('龙门架面拉',     'pull', 'cable'),
    ('高位下拉',       'pull', 'lat_pulldown'),
    ('坐姿划船',       'pull', 'seated_row'),
    ('杠铃深蹲',       'legs', 'barbell'),
    ('哑铃罗马尼亚硬拉', 'legs', 'dumbbell'),
    ('史密斯深蹲',     'legs', 'smith'),
    ('腿举',           'legs', 'leg_press'),
    ('腿屈伸',         'legs', 'leg_extension'),
    ('腿弯举',         'legs', 'leg_curl'),
    ('提踵',           'legs', 'calf_raise'),
    ('器械卷腹',       'abs',  'ab_crunch'),
    ('龙门架绳索卷腹', 'abs',  'cable');

CREATE TABLE training_session (
    id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id    bigint NOT NULL REFERENCES sys_user (id),
    date       date NOT NULL,
    type       text NOT NULL CHECK (type IN ('push', 'pull', 'legs_abs', 'rest')),
    start_at   timestamptz,
    end_at     timestamptz,
    notes      text,
    CHECK ((start_at IS NULL AND end_at IS NULL) OR
           (start_at IS NOT NULL AND end_at IS NOT NULL AND end_at > start_at
            AND date = (start_at AT TIME ZONE 'Asia/Shanghai')::date))
);

CREATE INDEX idx_training_session_range ON training_session
    (user_id, date DESC, start_at DESC NULLS LAST, id DESC);
CREATE INDEX idx_training_session_latest ON training_session
    (user_id, type, date DESC, start_at DESC NULLS LAST, id DESC);

CREATE TABLE training_set (
    session_id  bigint NOT NULL REFERENCES training_session (id) ON DELETE CASCADE,
    exercise_id bigint NOT NULL REFERENCES exercise (id),
    set_order   integer NOT NULL CHECK (set_order > 0),
    weight_kg   numeric NOT NULL CHECK (weight_kg BETWEEN 0 AND 1000 AND weight_kg = round(weight_kg, 2)),
    reps        integer NOT NULL CHECK (reps BETWEEN 1 AND 1000),
    rir         smallint NOT NULL CHECK (rir BETWEEN 0 AND 5),
    warmup      boolean NOT NULL,
    PRIMARY KEY (session_id, set_order)
);
