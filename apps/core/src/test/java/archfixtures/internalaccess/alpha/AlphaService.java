package archfixtures.internalaccess.alpha;

import archfixtures.internalaccess.beta.internal.BetaInternal;

public class AlphaService {
    public String call(BetaInternal beta) {
        return beta.secret();
    }
}
