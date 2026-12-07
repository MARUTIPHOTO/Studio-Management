package com.example

import org.junit.Assert.*
import org.junit.Test

/**
 * Example local unit test, which will execute on the development machine (host).
 *
 * See [testing documentation](http://d.android.com/tools/testing).
 */
class ExampleUnitTest {
  @Test
  fun addition_isCorrect() {
    assertEquals(4, 2 + 2)
  }

  @Test
  fun callSheet_generatesProperFormat() {
    val profile = com.example.data.model.StudioProfile(
      studioName = "Maruti Photo Studio",
      ownerName = "Kishorbhai Patel",
      mobileNumber = "9825012345",
      address = "Ahmedabad, Gujarat"
    )
    val event = com.example.data.model.EventBooking(
      id = 1L,
      customerId = 1L,
      customerName = "Charvik",
      customerMobile = "9876543210",
      eventName = "Wedding",
      eventDate = "25 Dec 2026",
      eventDateMillis = 1798156800000L,
      eventTime = "09:00 AM",
      eventLocation = "Ahmedabad",
      crewIdsCsv = "1",
      crewNames = "Vikram Singh (Drone Pilot)"
    )
    val crew = com.example.data.model.CrewMember(
      id = 1L,
      name = "Vikram Singh",
      mobile = "9898989898",
      role = "Drone Pilot",
      cameraEquipment = "DJI Mavic 3 Pro"
    )
    val sheet = com.example.util.CallSheetHelper.generateEventCallSheet(
      profile = profile,
      mainEvent = event,
      allCustomerEvents = listOf(event),
      allCrew = listOf(crew)
    )
    assertTrue(sheet.contains("MARUTI PHOTO STUDIO - EVENT CALL SHEET"))
    assertTrue(sheet.contains("Wedding"))
    assertTrue(sheet.contains("Charvik"))
    assertTrue(sheet.contains("Ahmedabad"))
    assertTrue(sheet.contains("9876543210"))

    // Test with customer phone masked
    val maskedSheet = com.example.util.CallSheetHelper.generateEventCallSheet(
      profile = profile,
      mainEvent = event,
      allCustomerEvents = listOf(event),
      allCrew = listOf(crew),
      includeCustomerPhone = false
    )
    assertTrue(maskedSheet.contains("[સુરક્ષા માટે છુપાવેલ / Protected]"))
    assertFalse(maskedSheet.contains("9876543210"))
  }

  @Test
  fun testAppStringsLocalization() {
    val gujarati = com.example.ui.strings.AppStrings.get(com.example.ui.strings.AppLanguage.GUJARATI)
    val hindi = com.example.ui.strings.AppStrings.get(com.example.ui.strings.AppLanguage.HINDI)
    val english = com.example.ui.strings.AppStrings.get(com.example.ui.strings.AppLanguage.ENGLISH)

    assertEquals("Google AdMob જાહેરાત સેટિંગ", gujarati.admobSettingsHeader)
    assertEquals("Google AdMob विज्ञापन सेटिंग्स", hindi.admobSettingsHeader)
    assertEquals("Google AdMob Ad Settings", english.admobSettingsHeader)

    assertNotNull(gujarati.admobBannerToggleLabel)
    assertNotNull(hindi.admobBannerToggleLabel)
    assertNotNull(english.admobBannerToggleLabel)
  }

  @Test
  fun testPhoneNormalizationAndFormatting() {
    assertEquals("9825012345", com.example.data.repository.StudioRepository.normalizePhone("9825012345"))
    assertEquals("9825012345", com.example.data.repository.StudioRepository.normalizePhone("+91 98250 12345"))
    assertEquals("9825012345", com.example.data.repository.StudioRepository.normalizePhone("09825012345"))

    // Test formatContactNumber:
    // Real numbers should NOT be masked
    assertEquals("+91 9825099999", com.example.data.model.formatContactNumber("9825099999"))
    assertEquals("+91 9879055555", com.example.data.model.formatContactNumber("+91 9879055555"))
    assertEquals("+91 9723011111", com.example.data.model.formatContactNumber("9723011111"))

    // Only dummy/sample numbers should be masked
    assertEquals("+91 XXXXX XX444", com.example.data.model.formatContactNumber("+91 XXXXX XX444"))
    assertEquals("+91 XXXXX XX444", com.example.data.model.formatContactNumber("9824055511"))
  }

  @Test
  fun testAlarmDateTimeAndReminderCalculation() {
    // Even if fallbackDateMillis has an arbitrary time of day (e.g. 9:45 PM),
    // parseEventDateTimeMillis must use the exact chosen eventDate and eventTime (10:00 AM).
    val wrongTimeFallback = java.util.Calendar.getInstance().apply {
      set(2026, java.util.Calendar.NOVEMBER, 25, 21, 45, 33)
      set(java.util.Calendar.MILLISECOND, 123)
    }.timeInMillis

    val parsed = com.example.receiver.AlarmScheduler.parseEventDateTimeMillis(
      eventDate = "25 Nov 2026",
      eventTime = "10:00 AM",
      fallbackDateMillis = wrongTimeFallback
    )

    val cal = java.util.Calendar.getInstance().apply { timeInMillis = parsed }
    assertEquals(2026, cal.get(java.util.Calendar.YEAR))
    assertEquals(java.util.Calendar.NOVEMBER, cal.get(java.util.Calendar.MONTH))
    assertEquals(25, cal.get(java.util.Calendar.DAY_OF_MONTH))
    assertEquals(10, cal.get(java.util.Calendar.HOUR_OF_DAY))
    assertEquals(0, cal.get(java.util.Calendar.MINUTE))
    assertEquals(0, cal.get(java.util.Calendar.SECOND))

    // Verify 1_day, 1_hour, and custom reminder calculations
    assertEquals(
      parsed - (24 * 60 * 60 * 1000L),
      com.example.receiver.AlarmScheduler.calculateReminderTimeMillis(parsed, "1_day")
    )
    assertEquals(
      parsed - (60 * 60 * 1000L),
      com.example.receiver.AlarmScheduler.calculateReminderTimeMillis(parsed, "1_hour")
    )
    val customMillis = parsed - (2 * 60 * 60 * 1000L)
    assertEquals(
      customMillis,
      com.example.receiver.AlarmScheduler.calculateReminderTimeMillis(parsed, "custom", customMillis)
    )
  }

  @Test
  fun testEarlyBirdSlotsAndYearlySubscriptionCalculations() {
    // First-200 global slot remaining calculations
    assertEquals(200, com.example.util.SubscriptionManager.computeEarlyBirdSlotsRemaining(200, 0))
    assertEquals(199, com.example.util.SubscriptionManager.computeEarlyBirdSlotsRemaining(200, 1))
    assertEquals(1, com.example.util.SubscriptionManager.computeEarlyBirdSlotsRemaining(200, 199))
    assertEquals(0, com.example.util.SubscriptionManager.computeEarlyBirdSlotsRemaining(200, 200))
    assertEquals(0, com.example.util.SubscriptionManager.computeEarlyBirdSlotsRemaining(200, 250))

    // 15-day trial countdown & clock-rollback protection
    val startMillis = 1_760_000_000_000L
    val oneDay = com.example.util.SubscriptionManager.ONE_DAY_MILLIS
    assertEquals(15, com.example.util.SubscriptionManager.calculateTrialDaysRemaining(startMillis, startMillis))
    assertEquals(5, com.example.util.SubscriptionManager.calculateTrialDaysRemaining(startMillis, startMillis + (10L * oneDay)))
    assertEquals(0, com.example.util.SubscriptionManager.calculateTrialDaysRemaining(startMillis, startMillis + (15L * oneDay)))
    assertEquals(0, com.example.util.SubscriptionManager.calculateTrialDaysRemaining(startMillis, startMillis + (20L * oneDay)))
    assertEquals(15, com.example.util.SubscriptionManager.calculateTrialDaysRemaining(startMillis, startMillis - (5L * oneDay)))

    // Exact 1-year (365 days) subscription expiry calculation
    val yearlyExpiry = com.example.util.SubscriptionManager.calculateYearlyExpiryMillis(startMillis)
    assertEquals(startMillis + (365L * oneDay), yearlyExpiry)
  }

  @Test
  fun testGooglePlayBillingProductMapping() {
    assertEquals("studio_monthly_99", com.example.util.PlayBillingManager.resolveProductId("monthly"))
    assertEquals("studio_monthly_99", com.example.util.PlayBillingManager.resolveProductId("studio_monthly_99"))
    assertEquals("studio_yearly_599", com.example.util.PlayBillingManager.resolveProductId("yearly"))
    assertEquals("studio_yearly_599", com.example.util.PlayBillingManager.resolveProductId("studio_yearly_599"))
    assertNull(com.example.util.PlayBillingManager.resolveProductId("invalid_plan"))

    assertEquals(
      com.example.util.SubscriptionManager.ONE_MONTH_MILLIS,
      com.example.util.PlayBillingManager.durationMillisForProduct("studio_monthly_99")
    )
    assertEquals(
      com.example.util.SubscriptionManager.ONE_YEAR_MILLIS,
      com.example.util.PlayBillingManager.durationMillisForProduct("studio_yearly_599")
    )
  }
}


