CREATE TABLE IF NOT EXISTS supply_order (
    id          VARCHAR(36)  NOT NULL PRIMARY KEY,
    item        VARCHAR(100) NOT NULL,
    quantity    INT          NOT NULL,
    unit_price  BIGINT       NOT NULL,
    requester   VARCHAR(60)  NOT NULL,
    ordered     BOOLEAN      NOT NULL DEFAULT FALSE
);
