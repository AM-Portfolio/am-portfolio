package com.am.common.amcommondata.model.asset.equity;

import com.am.common.amcommondata.model.asset.AssetModel;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonInclude.Include;

import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

@Data
@SuperBuilder
@NoArgsConstructor
@EqualsAndHashCode(callSuper = true)
@JsonInclude(Include.NON_NULL)
public class EquityModel extends AssetModel {
    // isin lives on AssetModel — do not redeclare (Spring Data Mongo uniqueness).
    private String companyName;
    private String sector;
    private String industry;
    private String marketCap;
    private String exchange;
    private String priceSource;
    private Double peRatio;
    private Double pbRatio;
    private Double dividendYield;
    private Double eps;
    private Integer sharesOutstanding;
    private String stockType; // Common, Preferred
    private String countryOfIncorporation;
    /** Broker holding status from Mongo `holdingStatus` (ACTIVE / CLOSED / …). */
    private String status;
    private Double gapQuantity;
    /** Target ETF slot weight (%) when line was added to basket. */
    private Double etfWeight;
    /** Original ETF constituent symbol this holding covers (for substitutes). */
    private String coversEtfSymbol;
}
