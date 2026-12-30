package org.metadatacenter.cedar.monitor.resources;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.metadatacenter.config.HibernateConfig;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class MySqlCountsResourceTest {

  @Test
  void forwardsVerifiedTlsTimezoneAndNonBlankTruststorePropertiesOnly() throws Exception {
    HibernateConfig config = new ObjectMapper().readValue("""
        {
          "url": "jdbc:mysql://127.0.0.1:3306/cedar_log",
          "user": "cedar_log_user",
          "password": "secret",
          "driverClass": "com.mysql.cj.jdbc.Driver",
          "properties": {
            "createDatabaseIfNotExist": "true",
            "sslMode": "VERIFY_CA",
            "allowPublicKeyRetrieval": "false",
            "serverTimezone": "UTC",
            "trustCertificateKeyStoreUrl": "",
            "trustCertificateKeyStorePassword": "   ",
            "trustCertificateKeyStoreType": "",
            "hibernate.dialect": "org.hibernate.dialect.MySQLDialect",
            "hibernate.hbm2ddl.auto": "validate"
          }
        }
        """, HibernateConfig.class);

    Properties props = MySqlCountsResource.buildDriverProperties(config);

    assertEquals("cedar_log_user", props.getProperty("user"));
    assertEquals("secret", props.getProperty("password"));
    assertEquals("VERIFY_CA", props.getProperty("sslMode"));
    assertEquals("false", props.getProperty("allowPublicKeyRetrieval"));
    assertEquals("UTC", props.getProperty("serverTimezone"));
    assertFalse(props.containsKey("createDatabaseIfNotExist"));
    assertFalse(props.containsKey("hibernate.dialect"));
    assertFalse(props.containsKey("hibernate.hbm2ddl.auto"));
    assertFalse(props.containsKey("trustCertificateKeyStoreUrl"));
    assertFalse(props.containsKey("trustCertificateKeyStorePassword"));
    assertFalse(props.containsKey("trustCertificateKeyStoreType"));
  }

  @Test
  void forwardsConfiguredTruststoreSettingsWhenPresent() throws Exception {
    HibernateConfig config = new ObjectMapper().readValue("""
        {
          "url": "jdbc:mysql://127.0.0.1:3306/cedar_messaging",
          "user": "cedar_msg",
          "password": "secret",
          "driverClass": "com.mysql.cj.jdbc.Driver",
          "properties": {
            "sslMode": "VERIFY_IDENTITY",
            "allowPublicKeyRetrieval": "false",
            "serverTimezone": "America/Los_Angeles",
            "trustCertificateKeyStoreUrl": "file:///etc/cedar/mysql-truststore.p12",
            "trustCertificateKeyStorePassword": "changeit",
            "trustCertificateKeyStoreType": "PKCS12"
          }
        }
        """, HibernateConfig.class);

    Properties props = MySqlCountsResource.buildDriverProperties(config);

    assertEquals("VERIFY_IDENTITY", props.getProperty("sslMode"));
    assertEquals("false", props.getProperty("allowPublicKeyRetrieval"));
    assertEquals("America/Los_Angeles", props.getProperty("serverTimezone"));
    assertEquals("file:///etc/cedar/mysql-truststore.p12", props.getProperty("trustCertificateKeyStoreUrl"));
    assertEquals("changeit", props.getProperty("trustCertificateKeyStorePassword"));
    assertEquals("PKCS12", props.getProperty("trustCertificateKeyStoreType"));
  }
}
