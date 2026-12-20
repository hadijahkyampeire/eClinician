package com.eclinician.exceptions;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;

/**
 * Postgres puts the clashing values in the error it raises — "Key (tenant_id,
 * national_id)=(hk-clinics, CM90...) already exists" — and the driver and Hibernate copy
 * that text into every exception wrapped around it. Logging any of those messages would
 * write a patient's phone number or government ID into the server log.
 */
@ExtendWith(OutputCaptureExtension.class)
class GlobalExceptionHandlerTests {

    private static final String NATIONAL_ID = "CM90012345678XYZ";
    private static final String PHONE = "+256 772 123456";

    @Test
    void aRefusedWriteLogsWhichRuleButNoPatientData(CapturedOutput output) {
        SQLException fromDriver = new SQLException(
                "ERROR: duplicate key value violates unique constraint \"uq_patients_tenant_national_id\"\n"
                        + "  Detail: Key (tenant_id, national_id, phone)=(hk-clinics, " + NATIONAL_ID
                        + ", " + PHONE + ") already exists.", "23505");
        ConstraintViolationException fromHibernate = new ConstraintViolationException(
                "could not execute statement [" + fromDriver.getMessage() + "]", fromDriver,
                "uq_patients_tenant_national_id");
        DataIntegrityViolationException fromSpring = new DataIntegrityViolationException(
                "could not execute statement; " + fromDriver.getMessage(), fromHibernate);

        var response = new GlobalExceptionHandler().integrity(fromSpring);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody()).doesNotContainValue(NATIONAL_ID);
        assertThat(output).contains("uq_patients_tenant_national_id")
                .doesNotContain(NATIONAL_ID)
                .doesNotContain(PHONE);
    }

    @Test
    void aRefusedWriteWithNoNamedConstraintStillLogsNoValues(CapturedOutput output) {
        DataIntegrityViolationException fromSpring = new DataIntegrityViolationException(
                "NULL not allowed for column; value " + PHONE);

        new GlobalExceptionHandler().integrity(fromSpring);

        assertThat(output).contains("Database constraint refused a write").doesNotContain(PHONE);
    }
}
