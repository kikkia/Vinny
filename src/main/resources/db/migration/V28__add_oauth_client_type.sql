ALTER TABLE `user_oauth_config`
    ADD COLUMN `client_type` varchar(16) NOT NULL DEFAULT 'TV',
    DROP PRIMARY KEY,
    ADD PRIMARY KEY (`id`, `client_type`);
