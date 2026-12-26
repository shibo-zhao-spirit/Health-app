INSERT INTO exercise (name, body_part, equipment_type) VALUES
    ('哑铃负重卷腹',     'abs', 'dumbbell'),
    ('哑铃侧屈',         'abs', 'dumbbell'),
    ('龙门架伐木转体',   'abs', 'cable'),
    ('龙门架抗旋转推举', 'abs', 'cable');

-- V4 已发布，保留原有外键、组序和小数精度检查，进一步收紧两项上限。
ALTER TABLE training_set ADD CONSTRAINT training_set_load_limits
    CHECK (weight_kg <= 500 AND reps <= 100);
