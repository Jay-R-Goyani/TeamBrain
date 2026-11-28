package archfixtures.cycle.alpha;

import archfixtures.cycle.beta.BetaService;

public class AlphaService {
    public BetaService beta() {
        return null;
    }
}
