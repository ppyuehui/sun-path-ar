package com.example.lumostrack;

import java.util.Calendar;
import java.util.Date;
import java.util.TimeZone;

public final class SunCalculator {
    public static final class Position {
        public final double azimuthDeg;
        public final double altitudeDeg;

        Position(double azimuthDeg, double altitudeDeg) {
            this.azimuthDeg = azimuthDeg;
            this.altitudeDeg = altitudeDeg;
        }
    }

    private SunCalculator() {}

    public static Position position(long timeMillis, double latitudeDeg, double longitudeDeg) {
        double jd = timeMillis / 86400000.0 + 2440587.5;
        double t = (jd - 2451545.0) / 36525.0;

        double l0 = normalize(280.46646 + t * (36000.76983 + t * 0.0003032));
        double m = normalize(357.52911 + t * (35999.05029 - 0.0001537 * t));
        double e = 0.016708634 - t * (0.000042037 + 0.0000001267 * t);

        double c = sin(m) * (1.914602 - t * (0.004817 + 0.000014 * t))
                + sin(2 * m) * (0.019993 - 0.000101 * t)
                + sin(3 * m) * 0.000289;
        double trueLongitude = l0 + c;
        double omega = 125.04 - 1934.136 * t;
        double apparentLongitude = trueLongitude - 0.00569 - 0.00478 * sin(omega);

        double seconds = 21.448 - t * (46.815 + t * (0.00059 - t * 0.001813));
        double meanObliquity = 23.0 + (26.0 + seconds / 60.0) / 60.0;
        double obliquity = meanObliquity + 0.00256 * cos(omega);
        double declination = Math.toDegrees(Math.asin(sin(obliquity) * sin(apparentLongitude)));

        double y = Math.pow(Math.tan(Math.toRadians(obliquity / 2.0)), 2);
        double eqTime = 4.0 * Math.toDegrees(
                y * sin(2 * l0) - 2 * e * sin(m)
                        + 4 * e * y * sin(m) * cos(2 * l0)
                        - 0.5 * y * y * sin(4 * l0)
                        - 1.25 * e * e * sin(2 * m));

        Calendar utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        utc.setTimeInMillis(timeMillis);
        double utcMinutes = utc.get(Calendar.HOUR_OF_DAY) * 60.0
                + utc.get(Calendar.MINUTE)
                + utc.get(Calendar.SECOND) / 60.0;
        double trueSolarMinutes = modulo(utcMinutes + eqTime + 4.0 * longitudeDeg, 1440.0);
        double hourAngle = trueSolarMinutes / 4.0 - 180.0;

        double lat = Math.toRadians(latitudeDeg);
        double dec = Math.toRadians(declination);
        double ha = Math.toRadians(hourAngle);
        double cosZenith = Math.sin(lat) * Math.sin(dec)
                + Math.cos(lat) * Math.cos(dec) * Math.cos(ha);
        cosZenith = Math.max(-1.0, Math.min(1.0, cosZenith));
        double altitude = 90.0 - Math.toDegrees(Math.acos(cosZenith));
        double azimuth = Math.toDegrees(Math.atan2(
                Math.sin(ha),
                Math.cos(ha) * Math.sin(lat) - Math.tan(dec) * Math.cos(lat))) + 180.0;
        return new Position(normalize(azimuth), altitude);
    }

    public static long localDayStart(long timeMillis) {
        Calendar calendar = Calendar.getInstance();
        calendar.setTime(new Date(timeMillis));
        calendar.set(Calendar.HOUR_OF_DAY, 0);
        calendar.set(Calendar.MINUTE, 0);
        calendar.set(Calendar.SECOND, 0);
        calendar.set(Calendar.MILLISECOND, 0);
        return calendar.getTimeInMillis();
    }

    private static double sin(double degrees) {
        return Math.sin(Math.toRadians(degrees));
    }

    private static double cos(double degrees) {
        return Math.cos(Math.toRadians(degrees));
    }

    private static double normalize(double degrees) {
        return modulo(degrees, 360.0);
    }

    private static double modulo(double value, double modulus) {
        return (value % modulus + modulus) % modulus;
    }
}
