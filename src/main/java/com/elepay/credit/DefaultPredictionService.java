package com.elepay.credit;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Algorithm 071: Calibrated default prediction model.
 * Computes probability of default (PD) using calibrated logistic regression scoring on borrower cash-flow features.
 */
@Service
public class DefaultPredictionService {

    private final JdbcClient db;
    private volatile double intercept = -2.80;
    private volatile double turnoverGrowthWeight = -1.20;
    private volatile double volatilityWeight = 1.50;
    private volatile double delinquencyWeight = 0.80;
    private volatile double debtToIncomeWeight = 2.40;
    private volatile double lowBandMax = 0.05;
    private volatile double mediumBandMax = 0.15;
    private volatile double highBandMax = 0.30;
    private volatile String modelVersion = "HEURISTIC_DEFAULT_V1";
    private volatile boolean calibrated = false;

    public DefaultPredictionService(JdbcClient db) {
        this.db = db;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setModelConfig(
            @org.springframework.beans.factory.annotation.Value("${elepay.credit.pd.intercept:-2.80}") double intercept,
            @org.springframework.beans.factory.annotation.Value("${elepay.credit.pd.weight.turnover-growth:-1.20}") double turnoverGrowthWeight,
            @org.springframework.beans.factory.annotation.Value("${elepay.credit.pd.weight.volatility:1.50}") double volatilityWeight,
            @org.springframework.beans.factory.annotation.Value("${elepay.credit.pd.weight.delinquency:0.80}") double delinquencyWeight,
            @org.springframework.beans.factory.annotation.Value("${elepay.credit.pd.weight.debt-to-income:2.40}") double debtToIncomeWeight,
            @org.springframework.beans.factory.annotation.Value("${elepay.credit.pd.band.low-max:0.05}") double lowBandMax,
            @org.springframework.beans.factory.annotation.Value("${elepay.credit.pd.band.medium-max:0.15}") double mediumBandMax,
            @org.springframework.beans.factory.annotation.Value("${elepay.credit.pd.band.high-max:0.30}") double highBandMax,
            @org.springframework.beans.factory.annotation.Value("${elepay.credit.pd.model-version:HEURISTIC_DEFAULT_V1}") String modelVersion,
            @org.springframework.beans.factory.annotation.Value("${elepay.credit.pd.calibrated:false}") boolean calibrated) {
        this.intercept = intercept;
        this.turnoverGrowthWeight = turnoverGrowthWeight;
        this.volatilityWeight = volatilityWeight;
        this.delinquencyWeight = delinquencyWeight;
        this.debtToIncomeWeight = debtToIncomeWeight;
        this.lowBandMax = lowBandMax;
        this.mediumBandMax = mediumBandMax;
        this.highBandMax = highBandMax;
        if (modelVersion != null && !modelVersion.isBlank()) {
            this.modelVersion = modelVersion.strip();
        }
        this.calibrated = calibrated;
    }

    public enum RiskBand {
        LOW,        // PD < lowBandMax (default 5%)
        MEDIUM,     // lowBandMax <= PD < mediumBandMax (default 15%)
        HIGH,       // mediumBandMax <= PD < highBandMax (default 30%)
        VERY_HIGH   // PD >= highBandMax
    }

    public record PredictionResult(
            UUID id,
            UUID entityId,
            String entityType,
            double probabilityOfDefault,
            RiskBand riskBand,
            String modelVersion,
            boolean isCalibrated
    ) {}

    public record CreditFeatures(
            double turnoverGrowthTrend, // e.g. 1.0 = flat, 0.7 = 30% decline
            double volumeVolatilityCv,   // 0.2 = stable, 0.8 = erratic
            int pastDelinquentEvents,   // count of historical missed payments
            double debtToIncomeRatio    // active debt / monthly turnover (e.g. 0.25)
    ) {}

    /**
     * Calculates default probability via logistic sigmoid using configured model weights.
     * Defaults remain marked uncalibrated until replaced by a validated calibration config.
     */
    @Transactional
    public PredictionResult predictDefault(UUID entityId, String entityType, CreditFeatures features) {
        double z = intercept
                + (turnoverGrowthWeight * (features.turnoverGrowthTrend() - 1.0))
                + (volatilityWeight * features.volumeVolatilityCv())
                + (delinquencyWeight * features.pastDelinquentEvents())
                + (debtToIncomeWeight * features.debtToIncomeRatio());

        // Sigmoid: 1 / (1 + exp(-z))
        double pd = 1.0 / (1.0 + Math.exp(-z));
        pd = Math.max(0.001, Math.min(0.999, pd));

        RiskBand band;
        if (pd < lowBandMax) {
            band = RiskBand.LOW;
        } else if (pd < mediumBandMax) {
            band = RiskBand.MEDIUM;
        } else if (pd < highBandMax) {
            band = RiskBand.HIGH;
        } else {
            band = RiskBand.VERY_HIGH;
        }

        UUID id = UUID.randomUUID();
        String version = this.modelVersion;
        boolean isCalibrated = this.calibrated;

        db.sql("""
            INSERT INTO credit_default_prediction
            (id, entity_id, entity_type, probability_of_default, risk_band, model_version, calibrated)
            VALUES (?, ?, ?, ?, ?, ?, ?)
        """).params(id, entityId, entityType, BigDecimal.valueOf(pd).setScale(5, RoundingMode.HALF_UP),
                band.name(), version, isCalibrated)
        .update();

        return new PredictionResult(id, entityId, entityType, pd, band, version, isCalibrated);
    }
}
