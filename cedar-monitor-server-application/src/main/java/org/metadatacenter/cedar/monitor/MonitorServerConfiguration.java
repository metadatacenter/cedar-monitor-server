package org.metadatacenter.cedar.monitor;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotNull;
import org.metadatacenter.cedar.util.dw.CedarMicroserviceConfiguration;

public class MonitorServerConfiguration extends CedarMicroserviceConfiguration {
  /** Empty defaults keep release simulations disabled until explicitly configured. */
  @JsonProperty @NotNull public String releaseImpactAdministrator = "";
  @JsonProperty @NotNull public String releaseImpactFile = "";
  @JsonProperty @NotNull public String releaseImpactSha256 = "";
}
