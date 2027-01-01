-- Same character set and collation as the CREATE DATABASE line in the README; V18 fails on MySQL's default one.
-- No database name: it applies to the one Testcontainers created, whatever it is called.
ALTER DATABASE CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
