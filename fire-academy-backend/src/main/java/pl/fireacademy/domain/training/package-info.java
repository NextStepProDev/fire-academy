/**
 * Holds one setting for the WHOLE persistence unit, not just this package: every TIME value, entity
 * columns and query parameters alike, is bound as a plain wall-clock hour, never through
 * {@code hibernate.jdbc.time_zone}.
 * <p>
 * That setting (UTC) is right for instants and wrong for an hour of the day. Hibernate turns a
 * {@code LocalTime} into {@code java.sql.Time} in the JVM's zone (Europe/Warsaw here) and binds it
 * through a UTC calendar, so 18:00 became 17:00. The {@code @JdbcType(LocalTimeJdbcType.class)} on
 * each hour field fixed the columns only: a parameter compared with one ({@code t.startTime <= :hour})
 * stayed on the old binding, an hour apart from the column. This registration covers both, and
 * {@code HourStorageIntegrationTest} pins it. It sits here because this package has the hour fields.
 */
@NullMarked
@JdbcTypeRegistration(value = LocalTimeJdbcType.class, registrationCode = Types.TIME)
package pl.fireacademy.domain.training;

import org.hibernate.annotations.JdbcTypeRegistration;
import org.hibernate.type.descriptor.jdbc.LocalTimeJdbcType;
import org.jspecify.annotations.NullMarked;

import java.sql.Types;
