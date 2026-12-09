#import <Contacts/Contacts.h>
#include <opus.h>

NS_ASSUME_NONNULL_BEGIN

@interface EZContactHistory : NSObject
@property(nonatomic, copy, readonly) NSData *token;
@property(nonatomic, copy, readonly) NSSet<NSString *> *changedIdentifiers;
+ (nullable instancetype)readStore:(CNContactStore *)store since:(NSData *)token excludingAuthor:(NSString *)author
    NS_SWIFT_NAME(read(store:since:excludingAuthor:));
@end

NS_ASSUME_NONNULL_END
