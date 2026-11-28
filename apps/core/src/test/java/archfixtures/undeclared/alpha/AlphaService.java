package archfixtures.undeclared.alpha;

import archfixtures.undeclared.beta.BetaApi;

public class AlphaService {
    public String call(BetaApi beta) {
        return beta.name();
    }
}
