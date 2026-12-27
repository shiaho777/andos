import CoreLocation
import Foundation
import WeatherKit

@main
struct AppleWeather {
    struct Request: Decodable {
        let id: String
        let time: Double
        let latitude: Double
        let longitude: Double
    }

    static func receive(_ fd: Int32) -> Request? {
        var buffer = [UInt8](repeating: 0, count: 1024)
        var data = Data()
        while data.count < buffer.count {
            let n = read(fd, &buffer, buffer.count)
            if n < 0 && errno == EINTR { continue }
            if n <= 0 { return nil }
            data.append(buffer, count: n)
            if data.last == 10 { break }
        }
        guard data.count <= buffer.count, data.last == 10,
              let request = try? JSONDecoder().decode(Request.self, from: data),
              UUID(uuidString: request.id) != nil, abs(Date().timeIntervalSince1970 - request.time) < 15,
              CLLocationCoordinate2DIsValid(CLLocationCoordinate2D(latitude: request.latitude, longitude: request.longitude))
        else { return nil }
        return request
    }

    static func fetch(_ location: CLLocation) async -> [String: Any] {
        let missing = weatherAuthorization()
        if missing != 0 {
            var keys = [String]()
            if missing > 0 && missing & 1 != 0 { keys.append("application-identifier") }
            if missing > 0 && missing & 2 != 0 { keys.append("com.apple.developer.weatherkit") }
            return ["error": "HakiOS.WeatherKit.Authorization", "code": missing, "missing": keys]
        }
        do {
            let (now, daily) = try await WeatherService.shared.weather(for: location, including: .current, .daily)
            let attribution = try await WeatherService.shared.attribution
            let days = daily.prefix(7).map { day -> [String: Any] in
                ["time": Int(day.date.timeIntervalSince1970), "symbol": day.symbolName,
                 "low": Int(day.lowTemperature.converted(to: .celsius).value.rounded()),
                 "high": Int(day.highTemperature.converted(to: .celsius).value.rounded())]
            }
            let forecast: [String: Any] = [
                "temperature": Int(now.temperature.converted(to: .celsius).value.rounded()),
                "time": Int(now.date.timeIntervalSince1970), "day": now.isDaylight ? 1 : 0,
                "condition": now.condition.description, "symbol": now.symbolName, "days": days,
                "legal": attribution.legalPageURL.absoluteString,
                "mark": attribution.combinedMarkDarkURL.absoluteString
            ]
            return ["forecast": forecast]
        } catch {
            let failure = error as NSError
            if let cause = failure.userInfo[NSUnderlyingErrorKey] as? NSError,
               cause.domain == NSCocoaErrorDomain, cause.code == NSXPCConnectionInterrupted {
                return ["error": cause.domain, "code": cause.code]
            }
            return ["error": failure.domain, "code": failure.code]
        }
    }

    static func main() {
        var sockets: UnsafeMutablePointer<Int32>?
        var count = 0
        guard launch_activate_socket("Forecast", &sockets, &count) == 0, let fds = sockets, count == 1 else { return }
        let listener = fds[0]
        free(fds)
        signal(SIGPIPE, SIG_IGN)
        DispatchQueue.global().asyncAfter(deadline: .now() + 15) { _exit(1) }
        let fd = accept(listener, nil, nil)
        close(listener)
        guard fd >= 0, let request = receive(fd) else { return }
        let channel = FileHandle(fileDescriptor: fd, closeOnDealloc: true)
        Task {
            let point = CLLocation(latitude: request.latitude, longitude: request.longitude)
            var result = await fetch(point)
            result["id"] = request.id
            if let data = try? JSONSerialization.data(withJSONObject: result) {
                try? channel.write(contentsOf: data)
            }
            try? channel.close()
            _exit(0)
        }
        RunLoop.main.run()
    }
}
