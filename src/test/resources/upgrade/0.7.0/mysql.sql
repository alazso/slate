-- MySQL dump 10.13  Distrib 8.4.13, for Linux (x86_64)
--
-- Host: localhost    Database: slate_2
-- ------------------------------------------------------
-- Server version	8.4.13

/*!40101 SET @OLD_CHARACTER_SET_CLIENT=@@CHARACTER_SET_CLIENT */;
/*!40101 SET @OLD_CHARACTER_SET_RESULTS=@@CHARACTER_SET_RESULTS */;
/*!40101 SET @OLD_COLLATION_CONNECTION=@@COLLATION_CONNECTION */;
/*!50503 SET NAMES utf8mb4 */;
/*!40103 SET @OLD_TIME_ZONE=@@TIME_ZONE */;
/*!40103 SET TIME_ZONE='+00:00' */;
/*!40014 SET @OLD_UNIQUE_CHECKS=@@UNIQUE_CHECKS, UNIQUE_CHECKS=0 */;
/*!40014 SET @OLD_FOREIGN_KEY_CHECKS=@@FOREIGN_KEY_CHECKS, FOREIGN_KEY_CHECKS=0 */;
/*!40101 SET @OLD_SQL_MODE=@@SQL_MODE, SQL_MODE='NO_AUTO_VALUE_ON_ZERO' */;
/*!40111 SET @OLD_SQL_NOTES=@@SQL_NOTES, SQL_NOTES=0 */;

--
-- Table structure for table `cooldowns`
--

DROP TABLE IF EXISTS `cooldowns`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `cooldowns` (
  `uuid` binary(16) NOT NULL,
  `crate_id` varchar(128) COLLATE utf8mb4_bin NOT NULL,
  `last_open_at` bigint NOT NULL,
  PRIMARY KEY (`uuid`,`crate_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Dumping data for table `cooldowns`
--

LOCK TABLES `cooldowns` WRITE;
/*!40000 ALTER TABLE `cooldowns` DISABLE KEYS */;
INSERT INTO `cooldowns` VALUES (0x6F1C2B7E3A4D4E5F8A9B0C1D2E3F4A5B,'nebula_vault',1797508800000),(0xD2E3F4A5B6C74D8E9F0123456789ABCD,'inferno_cache',1797496215250);
/*!40000 ALTER TABLE `cooldowns` ENABLE KEYS */;
UNLOCK TABLES;

--
-- Table structure for table `crate_anchors`
--

DROP TABLE IF EXISTS `crate_anchors`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `crate_anchors` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `crate_id` varchar(128) COLLATE utf8mb4_bin NOT NULL,
  `world_key` varchar(128) COLLATE utf8mb4_bin NOT NULL,
  `x` int NOT NULL,
  `y` int NOT NULL,
  `z` int NOT NULL,
  `created_at` bigint NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uq_crate_anchors_loc` (`world_key`,`x`,`y`,`z`)
) ENGINE=InnoDB AUTO_INCREMENT=4 DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Dumping data for table `crate_anchors`
--

LOCK TABLES `crate_anchors` WRITE;
/*!40000 ALTER TABLE `crate_anchors` DISABLE KEYS */;
INSERT INTO `crate_anchors` VALUES (1,'nebula_vault','minecraft:overworld',10,64,-20,1797595230000),(2,'inferno_cache','minecraft:the_nether',-5,70,3,1797595231000),(3,'market_cache','minecraft:overworld',0,70,0,1797595232000);
/*!40000 ALTER TABLE `crate_anchors` ENABLE KEYS */;
UNLOCK TABLES;

--
-- Table structure for table `open_log`
--

DROP TABLE IF EXISTS `open_log`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `open_log` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uuid` binary(16) NOT NULL,
  `crate_id` varchar(128) COLLATE utf8mb4_bin NOT NULL,
  `prize_id` varchar(128) COLLATE utf8mb4_bin NOT NULL,
  `prize_name` varchar(255) COLLATE utf8mb4_bin NOT NULL,
  `key_type` varchar(32) COLLATE utf8mb4_bin NOT NULL,
  `opened_at` bigint NOT NULL,
  PRIMARY KEY (`id`),
  KEY `idx_open_log_uuid_crate` (`uuid`,`crate_id`),
  KEY `idx_open_log_crate_opened_at` (`crate_id`,`opened_at` DESC),
  KEY `idx_open_log_uuid_opened_at` (`uuid`,`opened_at` DESC)
) ENGINE=InnoDB AUTO_INCREMENT=5 DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Dumping data for table `open_log`
--

LOCK TABLES `open_log` WRITE;
/*!40000 ALTER TABLE `open_log` DISABLE KEYS */;
INSERT INTO `open_log` VALUES (1,0x6F1C2B7E3A4D4E5F8A9B0C1D2E3F4A5B,'nebula_vault','chorus_snack','<gray>Chorus Snack Pack</gray>','PHYSICAL',1797595213000),(2,0x6F1C2B7E3A4D4E5F8A9B0C1D2E3F4A5B,'nebula_vault','echo_compass','<aqua>Echo Compass</aqua>','VIRTUAL',1797595214000),(3,0xD2E3F4A5B6C74D8E9F0123456789ABCD,'inferno_cache','blaze_fuel','Blaze Fuel','VIRTUAL',1797595215000),(4,0x80000000000040008000000000000001,'market_cache','coin_purse','<yellow>Coin Purse</yellow>','VIRTUAL',1797595216000);
/*!40000 ALTER TABLE `open_log` ENABLE KEYS */;
UNLOCK TABLES;

--
-- Table structure for table `open_operation_steps`
--

DROP TABLE IF EXISTS `open_operation_steps`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `open_operation_steps` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `operation_id` varchar(255) COLLATE utf8mb4_bin NOT NULL,
  `state` varchar(32) COLLATE utf8mb4_bin NOT NULL,
  `message` varchar(512) COLLATE utf8mb4_bin DEFAULT NULL,
  `created_at` bigint NOT NULL,
  PRIMARY KEY (`id`),
  KEY `idx_open_operation_steps_operation_created` (`operation_id`,`created_at`)
) ENGINE=InnoDB AUTO_INCREMENT=14 DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Dumping data for table `open_operation_steps`
--

LOCK TABLES `open_operation_steps` WRITE;
/*!40000 ALTER TABLE `open_operation_steps` DISABLE KEYS */;
INSERT INTO `open_operation_steps` VALUES (1,'cmd:6f1c2b7e-3a4d-4e5f-8a9b-0c1d2e3f4a5b:nebula_vault:1:0','CREATED','operation created',1797595217000),(2,'cmd:6f1c2b7e-3a4d-4e5f-8a9b-0c1d2e3f4a5b:nebula_vault:1:0','KEY_CONSUMED','key consumed',1797595218000),(3,'cmd:6f1c2b7e-3a4d-4e5f-8a9b-0c1d2e3f4a5b:nebula_vault:1:0','PRIZE_SELECTED','prize selected',1797595219000),(4,'cmd:6f1c2b7e-3a4d-4e5f-8a9b-0c1d2e3f4a5b:nebula_vault:1:0','DELIVERED','prize delivered',1797595220000),(5,'5d8e9f0a-1b2c-4d3e-8f4a-5b6c7d8e9f0a','CREATED','operation created',1797595221000),(6,'5d8e9f0a-1b2c-4d3e-8f4a-5b6c7d8e9f0a','KEY_CONSUMED','key consumed',1797595222000),(7,'5d8e9f0a-1b2c-4d3e-8f4a-5b6c7d8e9f0a','FAILED','inventory full',1797595223000),(8,'interact:80000000-0000-4000-8000-000000000001:nebula_vault:73500000000','CREATED','operation created',1797595224000),(9,'interact:80000000-0000-4000-8000-000000000001:nebula_vault:73500000000','KEY_CONSUMED','key consumed',1797595225000),(10,'interact:80000000-0000-4000-8000-000000000001:nebula_vault:73500000000','PRIZE_SELECTED','prize selected',1797595226000),(11,'interact:80000000-0000-4000-8000-000000000001:nebula_vault:73500000000','RECOVERABLE','delivery failed, queued pending',1797595227000),(12,'cmd:80000000-0000-4000-8000-000000000001:market_cache:3:0','CREATED','operation created',1797595228000),(13,'cmd:80000000-0000-4000-8000-000000000001:market_cache:3:0','KEY_CONSUMED','key consumed',1797595229000);
/*!40000 ALTER TABLE `open_operation_steps` ENABLE KEYS */;
UNLOCK TABLES;

--
-- Table structure for table `open_operations`
--

DROP TABLE IF EXISTS `open_operations`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `open_operations` (
  `operation_id` varchar(255) COLLATE utf8mb4_bin NOT NULL,
  `request_id` varchar(255) COLLATE utf8mb4_bin DEFAULT NULL,
  `uuid` binary(16) NOT NULL,
  `crate_id` varchar(128) COLLATE utf8mb4_bin NOT NULL,
  `key_type` varchar(32) COLLATE utf8mb4_bin NOT NULL,
  `state` varchar(32) COLLATE utf8mb4_bin NOT NULL,
  `prize_id` varchar(128) COLLATE utf8mb4_bin DEFAULT NULL,
  `error_message` varchar(512) COLLATE utf8mb4_bin DEFAULT NULL,
  `created_at` bigint NOT NULL,
  `updated_at` bigint NOT NULL,
  PRIMARY KEY (`operation_id`),
  KEY `idx_open_operations_request_uuid_crate` (`request_id`,`uuid`,`crate_id`),
  KEY `idx_open_operations_state_updated` (`state`,`updated_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Dumping data for table `open_operations`
--

LOCK TABLES `open_operations` WRITE;
/*!40000 ALTER TABLE `open_operations` DISABLE KEYS */;
INSERT INTO `open_operations` VALUES ('5d8e9f0a-1b2c-4d3e-8f4a-5b6c7d8e9f0a',NULL,0xD2E3F4A5B6C74D8E9F0123456789ABCD,'inferno_cache','PHYSICAL','FAILED',NULL,'inventory full',1797595221000,1797595223000),('cmd:6f1c2b7e-3a4d-4e5f-8a9b-0c1d2e3f4a5b:nebula_vault:1:0','cmd:6f1c2b7e-3a4d-4e5f-8a9b-0c1d2e3f4a5b:nebula_vault:1:0',0x6F1C2B7E3A4D4E5F8A9B0C1D2E3F4A5B,'nebula_vault','VIRTUAL','DELIVERED','echo_compass',NULL,1797595217000,1797595220000),('cmd:80000000-0000-4000-8000-000000000001:market_cache:3:0','cmd:80000000-0000-4000-8000-000000000001:market_cache:3:0',0x80000000000040008000000000000001,'market_cache','VIRTUAL','KEY_CONSUMED',NULL,NULL,1797595228000,1797595229000),('interact:80000000-0000-4000-8000-000000000001:nebula_vault:73500000000','interact:80000000-0000-4000-8000-000000000001:nebula_vault:73500000000',0x80000000000040008000000000000001,'nebula_vault','VIRTUAL','RECOVERABLE','starfall_trident','delivery failed, queued pending',1797595224000,1797595227000);
/*!40000 ALTER TABLE `open_operations` ENABLE KEYS */;
UNLOCK TABLES;

--
-- Table structure for table `pending_prizes`
--

DROP TABLE IF EXISTS `pending_prizes`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `pending_prizes` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `uuid` binary(16) NOT NULL,
  `crate_id` varchar(128) COLLATE utf8mb4_bin NOT NULL,
  `prize_id` varchar(128) COLLATE utf8mb4_bin NOT NULL,
  `created_at` bigint NOT NULL,
  PRIMARY KEY (`id`)
) ENGINE=InnoDB AUTO_INCREMENT=5 DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Dumping data for table `pending_prizes`
--

LOCK TABLES `pending_prizes` WRITE;
/*!40000 ALTER TABLE `pending_prizes` DISABLE KEYS */;
INSERT INTO `pending_prizes` VALUES (1,0x6F1C2B7E3A4D4E5F8A9B0C1D2E3F4A5B,'nebula_vault','echo_compass',1797595209000),(2,0x6F1C2B7E3A4D4E5F8A9B0C1D2E3F4A5B,'inferno_cache','blaze_fuel',1797595210000),(3,0x80000000000040008000000000000001,'nebula_vault','starfall_trident',1797595211000),(4,0x80000000000040008000000000000001,'market_cache','golden_ledger',1797595212000);
/*!40000 ALTER TABLE `pending_prizes` ENABLE KEYS */;
UNLOCK TABLES;

--
-- Table structure for table `pity`
--

DROP TABLE IF EXISTS `pity`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `pity` (
  `uuid` binary(16) NOT NULL,
  `crate_id` varchar(128) COLLATE utf8mb4_bin NOT NULL,
  `count` int NOT NULL DEFAULT '0',
  PRIMARY KEY (`uuid`,`crate_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Dumping data for table `pity`
--

LOCK TABLES `pity` WRITE;
/*!40000 ALTER TABLE `pity` DISABLE KEYS */;
INSERT INTO `pity` VALUES (0x6F1C2B7E3A4D4E5F8A9B0C1D2E3F4A5B,'nebula_vault',3),(0x80000000000040008000000000000001,'market_cache',6),(0xD2E3F4A5B6C74D8E9F0123456789ABCD,'inferno_cache',9);
/*!40000 ALTER TABLE `pity` ENABLE KEYS */;
UNLOCK TABLES;

--
-- Table structure for table `slate_currencies`
--

DROP TABLE IF EXISTS `slate_currencies`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `slate_currencies` (
  `id` varchar(64) COLLATE utf8mb4_bin NOT NULL,
  `name` varchar(128) COLLATE utf8mb4_bin NOT NULL,
  `symbol` varchar(32) COLLATE utf8mb4_bin DEFAULT NULL,
  `decimals` int NOT NULL DEFAULT '0',
  `default_balance` varchar(255) COLLATE utf8mb4_bin NOT NULL DEFAULT '0',
  `min_balance` varchar(255) COLLATE utf8mb4_bin NOT NULL DEFAULT '0',
  `max_balance` varchar(255) COLLATE utf8mb4_bin DEFAULT NULL,
  `transferable` tinyint(1) NOT NULL DEFAULT '0',
  `enabled` tinyint(1) NOT NULL DEFAULT '1',
  `created_at` bigint NOT NULL,
  `updated_at` bigint NOT NULL,
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Dumping data for table `slate_currencies`
--

LOCK TABLES `slate_currencies` WRITE;
/*!40000 ALTER TABLE `slate_currencies` DISABLE KEYS */;
/*!40000 ALTER TABLE `slate_currencies` ENABLE KEYS */;
UNLOCK TABLES;

--
-- Table structure for table `slate_currency_balances`
--

DROP TABLE IF EXISTS `slate_currency_balances`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `slate_currency_balances` (
  `account_type` varchar(32) COLLATE utf8mb4_bin NOT NULL,
  `account_id` varchar(128) COLLATE utf8mb4_bin NOT NULL,
  `currency_id` varchar(64) COLLATE utf8mb4_bin NOT NULL,
  `balance` varchar(255) COLLATE utf8mb4_bin NOT NULL,
  `updated_at` bigint NOT NULL,
  PRIMARY KEY (`account_type`,`account_id`,`currency_id`),
  KEY `idx_currency_balances_currency` (`currency_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Dumping data for table `slate_currency_balances`
--

LOCK TABLES `slate_currency_balances` WRITE;
/*!40000 ALTER TABLE `slate_currency_balances` DISABLE KEYS */;
/*!40000 ALTER TABLE `slate_currency_balances` ENABLE KEYS */;
UNLOCK TABLES;

--
-- Table structure for table `slate_currency_transactions`
--

DROP TABLE IF EXISTS `slate_currency_transactions`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `slate_currency_transactions` (
  `id` varchar(64) COLLATE utf8mb4_bin NOT NULL,
  `operation_id` varchar(255) COLLATE utf8mb4_bin DEFAULT NULL,
  `transaction_key` varchar(255) COLLATE utf8mb4_bin DEFAULT NULL,
  `account_type` varchar(32) COLLATE utf8mb4_bin NOT NULL,
  `account_id` varchar(128) COLLATE utf8mb4_bin NOT NULL,
  `provider_id` varchar(64) COLLATE utf8mb4_bin NOT NULL,
  `currency_id` varchar(64) COLLATE utf8mb4_bin NOT NULL,
  `type` varchar(64) COLLATE utf8mb4_bin NOT NULL,
  `amount` varchar(255) COLLATE utf8mb4_bin NOT NULL,
  `before_balance` varchar(255) COLLATE utf8mb4_bin DEFAULT NULL,
  `after_balance` varchar(255) COLLATE utf8mb4_bin DEFAULT NULL,
  `status` varchar(64) COLLATE utf8mb4_bin NOT NULL,
  `reason` varchar(255) COLLATE utf8mb4_bin NOT NULL,
  `metadata_json` text COLLATE utf8mb4_bin,
  `created_at` bigint NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `idx_currency_tx_unique_op_key` (`operation_id`,`transaction_key`),
  KEY `idx_currency_tx_account` (`account_type`,`account_id`,`created_at` DESC),
  KEY `idx_currency_tx_operation` (`operation_id`),
  KEY `idx_currency_tx_provider_currency` (`provider_id`,`currency_id`,`created_at` DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Dumping data for table `slate_currency_transactions`
--

LOCK TABLES `slate_currency_transactions` WRITE;
/*!40000 ALTER TABLE `slate_currency_transactions` DISABLE KEYS */;
/*!40000 ALTER TABLE `slate_currency_transactions` ENABLE KEYS */;
UNLOCK TABLES;

--
-- Table structure for table `slate_schema_version`
--

DROP TABLE IF EXISTS `slate_schema_version`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `slate_schema_version` (
  `version` int NOT NULL,
  `name` varchar(128) COLLATE utf8mb4_bin NOT NULL,
  `checksum` char(64) COLLATE utf8mb4_bin NOT NULL,
  `statements_done` int NOT NULL,
  `applied_at` bigint DEFAULT NULL,
  PRIMARY KEY (`version`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Dumping data for table `slate_schema_version`
--

LOCK TABLES `slate_schema_version` WRITE;
/*!40000 ALTER TABLE `slate_schema_version` DISABLE KEYS */;
INSERT INTO `slate_schema_version` VALUES (1,'init','e65c97caf34856e6d9169ea72c83e8c2565b4f2f7fc5f06407e8dd4cccfaf257',5,1797595199000),(2,'anchors','5535886c43a0dafb21d9bdd8af8282d01a743a622478299ea7a637a25ff7f127',1,1797595199000),(3,'missing_core_tables','791a6c059758e6accfe1f48470467084bfb36ba7f8a0a2b6fe0bf70f85effb46',1,1797595199000),(4,'open_operations','c5e1bd74db68907ecb196179185e8d18d7498873a3506e80df4692d029dc56e5',2,1797595199000),(5,'open_operation_id_lengths','619efde902d6bea0f78e1a2995d3d00f41d06b45d7e0042a188a0363f1f35b8d',1,1797595199000),(6,'open_log_indexes','4b79149b049bb2f1f798ab1afcd03650c0119963ea16ba0f4dc2117556000689',1,1797595199000),(7,'currency','57f130ec88a61d2cabd42c478f687b72700c8fd68d7198f38668725e2a9fc21f',3,1797595199000);
/*!40000 ALTER TABLE `slate_schema_version` ENABLE KEYS */;
UNLOCK TABLES;

--
-- Table structure for table `virtual_keys`
--

DROP TABLE IF EXISTS `virtual_keys`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `virtual_keys` (
  `uuid` binary(16) NOT NULL,
  `crate_id` varchar(128) COLLATE utf8mb4_bin NOT NULL,
  `amount` int NOT NULL DEFAULT '0',
  PRIMARY KEY (`uuid`,`crate_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Dumping data for table `virtual_keys`
--

LOCK TABLES `virtual_keys` WRITE;
/*!40000 ALTER TABLE `virtual_keys` DISABLE KEYS */;
INSERT INTO `virtual_keys` VALUES (0x6F1C2B7E3A4D4E5F8A9B0C1D2E3F4A5B,'inferno_cache',3),(0x6F1C2B7E3A4D4E5F8A9B0C1D2E3F4A5B,'nebula_vault',7),(0x80000000000040008000000000000001,'market_cache',4),(0xD2E3F4A5B6C74D8E9F0123456789ABCD,'nebula_vault',12);
/*!40000 ALTER TABLE `virtual_keys` ENABLE KEYS */;
UNLOCK TABLES;
/*!40103 SET TIME_ZONE=@OLD_TIME_ZONE */;

/*!40101 SET SQL_MODE=@OLD_SQL_MODE */;
/*!40014 SET FOREIGN_KEY_CHECKS=@OLD_FOREIGN_KEY_CHECKS */;
/*!40014 SET UNIQUE_CHECKS=@OLD_UNIQUE_CHECKS */;
/*!40101 SET CHARACTER_SET_CLIENT=@OLD_CHARACTER_SET_CLIENT */;
/*!40101 SET CHARACTER_SET_RESULTS=@OLD_CHARACTER_SET_RESULTS */;
/*!40101 SET COLLATION_CONNECTION=@OLD_COLLATION_CONNECTION */;
/*!40111 SET SQL_NOTES=@OLD_SQL_NOTES */;

-- Dump completed
