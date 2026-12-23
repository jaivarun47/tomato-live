CREATE TABLE tomato.actors (
    id uuid PRIMARY KEY,
    role varchar(16) NOT NULL CHECK (role IN ('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN')),
    capacity integer,
    latitude double precision,
    longitude double precision,
    CONSTRAINT actors_capacity_by_role CHECK (
        (role = 'RIDER' AND capacity IS NOT NULL AND capacity > 0)
        OR (role <> 'RIDER' AND capacity IS NULL)
    ),
    CONSTRAINT actors_coordinates_by_role CHECK (
        (role IN ('RESTAURANT', 'RIDER')
            AND latitude IS NOT NULL AND latitude BETWEEN -90 AND 90
            AND longitude IS NOT NULL AND longitude BETWEEN -180 AND 180)
        OR (role IN ('CUSTOMER', 'ADMIN') AND latitude IS NULL AND longitude IS NULL)
    )
);
