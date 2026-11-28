package archfixtures.valid.alpha;

import archfixtures.valid.beta.BetaApi;

public class AlphaService {
    public String call(BetaApi beta) {
        return beta.name();
    }
}
