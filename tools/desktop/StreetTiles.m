#import <MapKit/MapKit.h>
#import <objc/runtime.h>
#import <ImageIO/ImageIO.h>
#include <sqlite3.h>

static void report(NSString *message)
{
    [message writeToFile:@"/private/var/idroid/streets.log" atomically:YES encoding:NSUTF8StringEncoding error:nil];
}

@interface HKStreetTiles : MKTileOverlay
@property(nonatomic) CLLocationCoordinate2D center;
@property(nonatomic) NSInteger zoom;
@property(nonatomic, copy) NSString *credit;
@property(atomic) BOOL received;
@property(nonatomic) BOOL positioned;
@property(nonatomic) NSUInteger generation;
@property(nonatomic, weak) MKMapView *map;
- (void)recenter;
@end

@implementation HKStreetTiles {
    sqlite3 *_database;
    sqlite3_stmt *_query;
    dispatch_queue_t _worker;
    NSCache<NSNumber *, NSData *> *_cache;
    NSInteger _sourceMin, _sourceMax;
    NSUInteger _loaded, _hits, _parents, _missing;
}

- (instancetype)init
{
    self = [super initWithURLTemplate:nil];
    if (!self) return nil;
    if (sqlite3_open_v2("/private/var/idroid/streets.mbtiles", &_database, SQLITE_OPEN_READONLY, NULL)) return nil;
    sqlite3_limit(_database, SQLITE_LIMIT_LENGTH, 4194304);
    sqlite3_stmt *metadata = NULL;
    if (sqlite3_prepare_v2(_database, "SELECT name,value FROM metadata LIMIT 128", -1, &metadata, NULL)) return nil;
    NSMutableDictionary *values = [NSMutableDictionary dictionary];
    while (sqlite3_step(metadata) == SQLITE_ROW) {
        const char *name = (const char *)sqlite3_column_text(metadata, 0);
        const char *value = (const char *)sqlite3_column_text(metadata, 1);
        NSString *key = name ? [NSString stringWithUTF8String:name] : nil;
        NSString *text = value ? [NSString stringWithUTF8String:value] : nil;
        if (key && text) values[key] = text;
    }
    sqlite3_finalize(metadata);
    NSArray *center = [values[@"center"] componentsSeparatedByString:@","];
    if (center.count != 3) return nil;
    _center = CLLocationCoordinate2DMake([center[1] doubleValue], [center[0] doubleValue]);
    _zoom = [center[2] integerValue];
    _credit = [values[@"attribution"] copy] ?: [values[@"name"] copy];
    if (!CLLocationCoordinate2DIsValid(_center) || fabs(_center.latitude) > 85.051129 ||
        _zoom < 0 || _zoom > 22 || !_credit.length) return nil;
    _sourceMin = [values[@"minzoom"] integerValue];
    _sourceMax = values[@"maxzoom"] ? [values[@"maxzoom"] integerValue] : 22;
    if (_sourceMin < 0 || _sourceMin > _zoom || _sourceMax < _zoom || _sourceMax > 22) return nil;
    self.minimumZ = _sourceMin;
    self.maximumZ = MIN(22, _sourceMax + 3);
    _cache = [NSCache new];
    _cache.countLimit = 192;
    _cache.totalCostLimit = 8 * 1024 * 1024;
    self.tileSize = CGSizeMake(256, 256);
    self.canReplaceMapContent = YES;
    _worker = dispatch_queue_create("com.hakios.street-tiles", DISPATCH_QUEUE_SERIAL);
    if (sqlite3_prepare_v2(_database, "SELECT tile_data FROM tiles WHERE zoom_level=? AND tile_column=? AND tile_row=?",
                           -1, &_query, NULL)) return nil;
    return self;
}

- (void)dealloc
{
    sqlite3_finalize(_query);
    sqlite3_close(_database);
}

static NSData *subtile(NSData *data, NSInteger x, NSInteger y, NSInteger factor)
{
    CGImageSourceRef source = CGImageSourceCreateWithData((__bridge CFDataRef)data, NULL);
    if (!source) return nil;
    NSDictionary *info = CFBridgingRelease(CGImageSourceCopyPropertiesAtIndex(source, 0, NULL));
    NSUInteger side = [info[(__bridge NSString *)kCGImagePropertyPixelWidth] unsignedIntegerValue];
    NSUInteger height = [info[(__bridge NSString *)kCGImagePropertyPixelHeight] unsignedIntegerValue];
    CGImageRef image = side == height && side >= 128 && side <= 1024 && !(side % factor)
        ? CGImageSourceCreateImageAtIndex(source, 0, NULL) : NULL;
    CFRelease(source);
    if (!image) return nil;
    CGFloat width = side / factor;
    CGImageRef part = CGImageCreateWithImageInRect(image, CGRectMake(x % factor * width, y % factor * width, width, width));
    CGImageRelease(image);
    if (!part) return nil;
    NSData *result = UIImagePNGRepresentation([UIImage imageWithCGImage:part]);
    CGImageRelease(part);
    return result;
}

- (NSData *)tileAtX:(NSInteger)x y:(NSInteger)y zoom:(NSInteger)z
{
    NSNumber *key = @((z << 44) | (x << 22) | y);
    NSData *cached = [_cache objectForKey:key];
    if (cached) {
        _hits++;
        return cached;
    }
    for (NSInteger depth = 0; depth <= 3 && z - depth >= _sourceMin; depth++) {
        NSInteger level = z - depth;
        if (level > _sourceMax) continue;
        sqlite3_bind_int64(_query, 1, level);
        sqlite3_bind_int64(_query, 2, x >> depth);
        sqlite3_bind_int64(_query, 3, (1 << level) - 1 - (y >> depth));
        NSData *tile = nil;
        if (sqlite3_step(_query) == SQLITE_ROW) {
            const void *bytes = sqlite3_column_blob(_query, 0);
            int size = sqlite3_column_bytes(_query, 0);
            if (bytes && size > 0) tile = [NSData dataWithBytes:bytes length:size];
        }
        sqlite3_reset(_query);
        if (!tile) continue;
        if (depth) {
            tile = subtile(tile, x, y, 1 << depth);
            if (!tile) continue;
            _parents++;
        }
        [_cache setObject:tile forKey:key cost:tile.length];
        return tile;
    }
    return nil;
}

- (void)loadTileAtPath:(MKTileOverlayPath)path result:(void (^)(NSData *, NSError *))result
{
    dispatch_async(_worker, ^{
        @autoreleasepool {
            NSData *tile = nil;
            if (path.z >= 0 && path.z <= 22 && path.y >= 0 && path.y < (1 << path.z))
                tile = [self tileAtX:path.x & ((1 << path.z) - 1) y:path.y zoom:path.z];
            if (tile) {
                self.received = YES;
                self->_loaded++;
            } else {
                self->_missing++;
            }
            result(tile, tile ? nil : [NSError errorWithDomain:NSCocoaErrorDomain code:NSFileReadNoSuchFileError userInfo:nil]);
            if (tile && (self->_loaded == 1 || !(self->_loaded % 8)))
                report([NSString stringWithFormat:@"Maps MKTileOverlay loaded=%lu z=%ld hits=%lu parents=%lu missing=%lu\n",
                        (unsigned long)self->_loaded, (long)path.z, (unsigned long)self->_hits,
                        (unsigned long)self->_parents, (unsigned long)self->_missing]);
            else if (!self->_loaded && self->_missing == 1)
                report([NSString stringWithFormat:@"No tile at %ld/%ld/%ld\n",
                        (long)path.z, (long)path.x, (long)path.y]);
        }
    });
}

- (void)recenter
{
    MKMapView *map = self.map;
    if (!map.window || CGRectIsEmpty(map.bounds)) return;
    MKMapPoint point = MKMapPointForCoordinate(self.center);
    double width = MKMapSizeWorld.width * map.bounds.size.width / (256.0 * (1 << self.zoom));
    double height = width * map.bounds.size.height / map.bounds.size.width;
    [map setVisibleMapRect:MKMapRectMake(point.x - width / 2, point.y - height / 2, width, height) animated:NO];
}
@end

static MKMapView *mainMap(UIView *view)
{
    if (view.hidden || !view.alpha) return nil;
    if ([view isKindOfClass:MKMapView.class] && view.bounds.size.height >= view.window.bounds.size.height * 0.7)
        return (MKMapView *)view;
    for (UIView *child in view.subviews) {
        MKMapView *map = mainMap(child);
        if (map) return map;
    }
    return nil;
}

@interface HKStreetDelegate : NSObject<MKMapViewDelegate>
@property(nonatomic, weak) id<MKMapViewDelegate> target;
@end

@implementation HKStreetDelegate

- (BOOL)respondsToSelector:(SEL)selector
{
    return [super respondsToSelector:selector] || [_target respondsToSelector:selector];
}

- (id)forwardingTargetForSelector:(SEL)selector
{
    return _target;
}

- (MKOverlayRenderer *)mapView:(MKMapView *)map rendererForOverlay:(id<MKOverlay>)overlay
{
    if ([overlay isKindOfClass:HKStreetTiles.class])
        return [[MKTileOverlayRenderer alloc] initWithTileOverlay:(MKTileOverlay *)overlay];
    if ([_target respondsToSelector:_cmd]) return [_target mapView:map rendererForOverlay:overlay];
    return nil;
}
@end

static void ensureTiles(HKStreetTiles *tiles, int attempt)
{
    MKMapView *map = tiles.map;
    if (!map.window || UIApplication.sharedApplication.applicationState != UIApplicationStateActive) return;
    static char renderer;
    HKStreetDelegate *delegate = objc_getAssociatedObject(map, &renderer);
    if (!delegate || map.delegate != delegate) {
        delegate = [HKStreetDelegate new];
        delegate.target = map.delegate;
        objc_setAssociatedObject(map, &renderer, delegate, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
        map.delegate = delegate;
        tiles.received = NO;
        attempt = 0;
    }
    if (![map.overlays containsObject:tiles]) {
        tiles.received = NO;
        attempt = 0;
        [map addOverlay:tiles level:MKOverlayLevelAboveRoads];
    }
    if (!tiles.positioned) {
        tiles.positioned = YES;
        [tiles recenter];
    }
    NSUInteger generation = ++tiles.generation;
    if (!tiles.received && attempt > 0 && attempt <= 3) {
        MKOverlayRenderer *active = [map rendererForOverlay:tiles];
        if ([active isKindOfClass:MKTileOverlayRenderer.class]) [(MKTileOverlayRenderer *)active reloadData];
    }
    int next = tiles.received ? 4 : MIN(4, attempt + 1);
    __weak HKStreetTiles *weakTiles = tiles;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_SEC << MIN(2, attempt)), dispatch_get_main_queue(), ^{
        HKStreetTiles *current = weakTiles;
        if (current.generation == generation) ensureTiles(current, next);
    });
}

static void attachTiles(int attempts)
{
    for (UIScene *scene in UIApplication.sharedApplication.connectedScenes) {
        if (![scene isKindOfClass:UIWindowScene.class]) continue;
        MKMapView *map = mainMap(((UIWindowScene *)scene).keyWindow);
        if (!map || !map.delegate || CGRectIsEmpty(map.bounds) || !map.window) continue;
        static char key;
        HKStreetTiles *tiles = objc_getAssociatedObject(map, &key);
        if (tiles) {
            ensureTiles(tiles, 0);
            return;
        }
        tiles = [HKStreetTiles new];
        if (!tiles) {
            report(@"Cannot read street tiles\n");
            return;
        }
        objc_setAssociatedObject(map, &key, tiles, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
        tiles.map = map;
        report(@"Maps requesting street tiles\n");
        ensureTiles(tiles, 0);
        UIButton *label = [UIButton buttonWithType:UIButtonTypeSystem];
        [label setTitle:tiles.credit forState:UIControlStateNormal];
        [label addTarget:tiles action:@selector(recenter) forControlEvents:UIControlEventTouchUpInside];
        label.accessibilityHint = @"Return to offline map center";
        label.tintColor = UIColor.labelColor;
        label.backgroundColor = [UIColor.systemBackgroundColor colorWithAlphaComponent:0.86];
        label.titleLabel.font = [UIFont systemFontOfSize:10];
        label.titleLabel.adjustsFontSizeToFitWidth = YES;
        label.frame = CGRectMake(8, map.safeAreaInsets.top + 104,
                                 MIN(map.bounds.size.width - 62, label.intrinsicContentSize.width + 12), 28);
        label.autoresizingMask = UIViewAutoresizingFlexibleWidth;
        [map addSubview:label];
        return;
    }
    if (attempts > 0) dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 500 * NSEC_PER_MSEC),
        dispatch_get_main_queue(), ^{ attachTiles(attempts - 1); });
    else report(@"No active MKMapView\n");
}

__attribute__((constructor)) static void install(void)
{
    report(@"Waiting for Maps\n");
    [NSNotificationCenter.defaultCenter addObserverForName:UIApplicationDidBecomeActiveNotification
        object:nil queue:NSOperationQueue.mainQueue usingBlock:^(NSNotification *note) {
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 2 * NSEC_PER_SEC), dispatch_get_main_queue(), ^{
                if (UIApplication.sharedApplication.applicationState == UIApplicationStateActive) attachTiles(12);
            });
        }];
}
