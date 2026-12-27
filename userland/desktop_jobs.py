def widget_jobs():
    jobs = []

    def widget_job(label, executable, services, **options):
        job = {
            "Label": label,
            "ProgramArguments": ["/System/Library/PrivateFrameworks/" + executable],
            "MachServices": dict.fromkeys(services, True),
            "StandardErrorPath": "/dev/console",
            "UserName": "mobile",
            "EnablePressuredExit": True,
            **options,
        }
        jobs.append(job)

    widget_job("com.apple.chronod", "ChronoCore.framework/Support/chronod",
               ["com.apple.chronoservices", "com.apple.chrono.widgetcenterconnection"],
               POSIXSpawnType="Interactive", ThrottleInterval=3)
    widget_job("com.apple.email.maild", "EmailDaemon.framework/maild",
               ["com.apple.email.maild", "com.apple.mobilemail.services.xpc",
                "com.apple.usernotifications.delegate.com.apple.mobilemail"],
               POSIXSpawnType="Adaptive", EnableTransactions=True)
    widget_job("com.apple.weatherd", "WeatherDaemon.framework/weatherd",
               ["com.apple.weatherd.weatherkit"], ProcessType="Adaptive", EnableTransactions=True)
    widget_job("com.apple.sleepd", "SleepDaemon.framework/sleepd",
               ["com.apple.sleepd.sleepserver", "com.apple.private.alloy.sleep.classd-idswake"],
               POSIXSpawnType="Interactive", EnableTransactions=True,
               EnvironmentVariables={"OS_ACTIVITY_ENABLE_DYNAMIC": "1"})
    widget_job("com.apple.geod", "GeoServices.framework/geod",
               ["com.apple.geod", "com.apple.geod.cachedelete"], POSIXSpawnType="Adaptive",
               EnvironmentVariables={"DEFAULT_NETWORK_PRIVACY_LEVEL": "public"})
    widget_job("com.apple.navd", "MapsSupport.framework/navd",
               ["com.apple.navd", "com.apple.navd.recentLocationsService", "com.apple.navigationListener",
                "com.apple.navigationServer", "com.apple.navigationService", "com.apple.maps.virtualgarage.server",
                "com.apple.navd.routegenius"], POSIXSpawnType="Adaptive")
    return jobs
